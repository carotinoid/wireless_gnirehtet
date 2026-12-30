package io.github.carotinoid.wgni

import java.nio.ByteBuffer
import java.util.concurrent.CountDownLatch
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.Semaphore
import java.util.concurrent.TimeUnit.MILLISECONDS
import java.util.concurrent.TimeUnit.SECONDS
import java.util.concurrent.atomic.AtomicLong
import kotlin.concurrent.thread
import org.junit.Assert.*
import org.junit.Test

class AwareSenderTest {
    private val writes = LinkedBlockingQueue<ByteArray>()
    private val errors = LinkedBlockingQueue<Exception>()
    private val resume = Semaphore(0)
    private val now = AtomicLong(0)
    private val first = relayTcpPacket(100)

    private fun tcpPacket(size: Int, port: Short, flags: Int = 0x10) = sealRelayPacket(
        relayTcpPacket(size, flags).apply { ByteBuffer.wrap(this).putShort(20, port) }
    )

    private fun udpPacket(size: Int, srcPort: Int = 40000, dstPort: Int = 443) = ByteArray(size).apply {
        this[0] = 0x45
        this[2] = (size ushr 8).toByte()
        this[3] = size.toByte()
        this[8] = 64
        this[9] = 17
        byteArrayOf(10, 0, 0, 2).copyInto(this, 12)
        byteArrayOf(8, 8, 4, 4).copyInto(this, 16)
        ByteBuffer.wrap(this).putShort(20, srcPort.toShort())
        ByteBuffer.wrap(this).putShort(22, dstPort.toShort())
        val udpLen = size - 20
        this[24] = (udpLen ushr 8).toByte()
        this[25] = udpLen.toByte()
    }

    private fun expect(bytes: ByteArray) {
        val actual = requireNotNull(writes.poll(3, SECONDS)) { "Missing write, errors: $errors" }
        assertArrayEquals(bytes, actual)
    }

    private fun blocked(
        host: Boolean,
        initial: ByteArray = first,
        maxPending: Int = AwareSender.MAX_PENDING,
        maxBytes: Int = AwareSender.MAX_BYTES,
        udpDropPackets: Int = AwareSender.UDP_DROP_PACKETS,
        udpDropBytes: Int = AwareSender.UDP_DROP_BYTES,
        udpDropWriteMs: Long = AwareSender.UDP_DROP_WRITE_MS,
        udpStaleMs: Long = AwareSender.UDP_STALE_MS,
        action: AwareSender.() -> Unit
    ) {
        resume.drainPermits()
        var writingFirst = true
        AwareSender(
            host = host,
            send = { buf, n ->
                writes.add(buf.copyOf(n))
                if (writingFirst) {
                    writingFirst = false
                    check(resume.tryAcquire(5, SECONDS))
                }
                n
            },
            failure = { errors.add(it) },
            clock = now::get,
            maxPending = maxPending,
            maxBytes = maxBytes,
            udpDropPackets = udpDropPackets,
            udpDropBytes = udpDropBytes,
            udpDropWriteMs = udpDropWriteMs,
            udpStaleMs = udpStaleMs
        ).use { sender ->
            try {
                sender.enqueue(initial, initial.size)
                expect(initial)
                sender.action()
            } finally {
                sender.close()
                resume.release()
            }
        }
        assertNull(errors.poll())
    }

    @Test fun normalPassthroughPreservesOrderWithZeroDrops() {
        val packets = listOf(
            tcpPacket(100, 443),
            udpPacket(1200, dstPort = 443),
            tcpPacket(40, 443),
            codedDnsPacket(false)
        )
        AwareSender(
            host = false,
            send = { buf, n -> writes.add(buf.copyOf(n)); n },
            failure = { errors.add(it) },
            clock = now::get
        ).use { sender ->
            for (p in packets) {
                sender.enqueue(p, p.size)
                expect(p)
            }
            assertEquals(0L, sender.udpDropped)
            assertEquals(0, sender.pending())
        }
        assertNull(errors.poll())
    }

    @Test fun shedsNonDnsUdpOnStallQueuePacketsOrQueueBytesWhileKeepingTcpAndLargeDns() {
        val dnsQueryLarge = udpPacket(700, srcPort = 51000, dstPort = 53)
        val nonDnsUdp = udpPacket(1200, dstPort = 443)
        val tcp = tcpPacket(200, 445)
        blocked(host = false, udpDropPackets = 2, udpDropBytes = 2000, udpDropWriteMs = 100) {
            // Stalled write triggers immediate shedding even when queue is empty.
            now.set(100)
            enqueue(nonDnsUdp, nonDnsUdp.size)
            assertEquals(1L, udpDropped)
            assertEquals(0, pending())

            // Unstall clock; DNS > 540 B and TCP still enter normally.
            now.set(50)
            enqueue(dnsQueryLarge, dnsQueryLarge.size)
            enqueue(tcp, tcp.size)
            // Now queuedPackets == 2 == udpDropPackets, so UDP drops without blocking.
            enqueue(nonDnsUdp, nonDnsUdp.size)
            assertEquals(2L, udpDropped)
            assertEquals(2, pending())

            resume.release()
            expect(dnsQueryLarge)
            expect(tcp)
            assertNull(writes.poll(50, MILLISECONDS))
        }

        // Byte-threshold shedding when packet count is still below udpDropPackets.
        val bigTcp = tcpPacket(1500, 446)
        blocked(host = true, udpDropPackets = 16, udpDropBytes = 2000, udpDropWriteMs = 10_000) {
            enqueue(bigTcp, bigTcp.size)
            enqueue(udpPacket(600, srcPort = 40000, dstPort = 443), 600) // 1500 + 600 > 2000 -> drop
            assertEquals(1L, udpDropped)
            val dnsReplyLarge = udpPacket(700, srcPort = 53, dstPort = 51000)
            enqueue(dnsReplyLarge, dnsReplyLarge.size) // Port 53 reply is never dropped
            assertEquals(1L, udpDropped)
            resume.release()
            expect(bigTcp)
            expect(dnsReplyLarge)
        }
    }

    @Test fun writerDropsStaleQueuedNonDnsUdpBeforeSending() {
        val freshUdp = udpPacket(500, dstPort = 443)
        val dns = codedDnsPacket(false)
        blocked(host = false, udpStaleMs = 500) {
            now.set(100)
            enqueue(freshUdp, freshUdp.size)
            enqueue(dns, dns.size)
            now.set(600) // elapsed == 500 ms >= udpStaleMs
            resume.release()
            expect(dns)
            assertEquals(1L, udpDropped)
            assertNull(writes.poll(50, MILLISECONDS))
        }
    }

    @Test fun ackDnsAndSynOvertakeOtherFlowsWhilePreservingPerFlowOrderAndBarriers() {
        // Receiver: ACK > DNS query / TCP SYN, same flow stays FIFO.
        blocked(host = false) {
            val flowA = tcpPacket(100, 443)
            val ackA = tcpPacket(40, 443)
            val flowB = tcpPacket(110, 444)
            val dnsB = codedDnsPacket(false, id = 1)
            val synC = tcpPacket(40, 445, flags = 0x02)
            val ackD = tcpPacket(40, 446)
            for (p in listOf(flowA, ackA, flowB, dnsB, synC, ackD)) enqueue(p, p.size)
            resume.release()
            expect(ackD)
            expect(flowA)
            expect(ackA)
            expect(dnsB)
            expect(flowB)
            expect(synC)
        }

        // Provider: matched DNS reply and SYN-ACK (including with TCP options) overtake other flows; barrier stops promotion.
        blocked(host = true) {
            val query = codedDnsPacket(false, id = 7)
            observeQuery(query, query.size)
            val dnsReply = codedDnsPacket(true, id = 7)
            val synAckWithOptions = sealRelayPacket(
                relayTcpPacket(52, flags = 0x12).apply {
                    ByteBuffer.wrap(this).putShort(20, 448)
                    this[32] = 0x80.toByte()
                }
            )
            val barrier = codedDnsPacket(true, id = 8).apply { this[25] = 0 }
            val blockedAck = tcpPacket(40, 449)
            for (p in listOf(first, dnsReply, synAckWithOptions, barrier, blockedAck)) enqueue(p, p.size)
            resume.release()
            expect(dnsReply)
            expect(first)
            expect(synAckWithOptions)
            expect(barrier)
            expect(blockedAck)
        }

        // Receiver: a DNS packet at the head is overtaken only by an ACK, not a later SYN.
        blocked(host = false) {
            val headDns = codedDnsPacket(false, id = 9)
            val laterSyn = tcpPacket(40, 450, flags = 0x02)
            val laterAck = tcpPacket(40, 451)
            for (p in listOf(headDns, laterSyn, laterAck)) enqueue(p, p.size)
            resume.release()
            expect(laterAck)
            expect(headDns)
            expect(laterSyn)
        }
    }

    @Test fun reservedOverflowSlotsAdmitAckAndDnsWhenQueueIsFull() {
        val ack = tcpPacket(40, 444)
        val dns = codedDnsPacket(false, id = 3)
        blocked(host = false, maxPending = 1, maxBytes = 200) {
            enqueue(first, first.size) // fills regular slot (1/1)
            enqueue(ack, ack.size)     // reserved ACK slot
            enqueue(dns, dns.size)     // reserved DNS slot
            assertEquals(3, pending())
            resume.release()
            expect(ack)
            expect(first)
            expect(dns)
        }
    }

    @Test fun closeWakesBlockedProducerWithoutSpuriousFailure() {
        val blocking = CountDownLatch(1)
        val releaseSend = Semaphore(0)
        val errorsFound = LinkedBlockingQueue<Exception>()
        val sender = AwareSender(
            host = false,
            send = { _, n ->
                blocking.countDown()
                releaseSend.tryAcquire(5, SECONDS)
                n
            },
            failure = { errorsFound.add(it) },
            clock = now::get,
            maxPending = 1,
            maxBytes = 200
        )
        try {
            sender.enqueue(first, first.size)
            assertTrue(blocking.await(3, SECONDS))
            sender.enqueue(first, first.size) // fills queue
            val entered = CountDownLatch(1)
            val producerDone = CountDownLatch(1)
            val t = thread {
                entered.countDown()
                sender.enqueue(first, first.size) // blocks until close()
                producerDone.countDown()
            }
            assertTrue(entered.await(3, SECONDS))
            Thread.sleep(30)
            sender.close()
            assertTrue(producerDone.await(3, SECONDS))
            t.join(1_000)
            assertTrue(errorsFound.isEmpty())
        } finally {
            sender.close()
            releaseSend.release()
        }
    }
}
