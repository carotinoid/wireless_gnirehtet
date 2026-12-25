package io.github.carotinoid.wgni

import java.io.DataInputStream
import java.io.IOException
import java.util.concurrent.CountDownLatch
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit.MILLISECONDS
import java.util.concurrent.TimeUnit.SECONDS
import kotlin.concurrent.thread
import org.junit.Assert.*
import org.junit.Test

class ClassicBatcherTest {
    private val writes = LinkedBlockingQueue<Pair<ByteArray, Int>>()
    private val errors = LinkedBlockingQueue<Exception>()
    private val release = CountDownLatch(1)
    private val idle = relayTcpPacket(100)

    // Hold one write in flight. This lets the producer fill a second buffer
    // deterministically, without relying on the scheduler or a sleep.
    private fun blocked(host: Boolean, action: (ClassicBatcher) -> Unit) {
        ClassicBatcher(host, { buf, offset, size, saved ->
            writes.add(buf.copyOfRange(offset, offset + size) to saved)
            check(release.await(5, SECONDS))
        }, { errors.add(it) }).use { batcher ->
            try {
                batcher.enqueue(idle, idle.size)
                expect(idle) // A lone small packet cannot wait for the next packet.
                action(batcher)
            } finally {
                release.countDown()
            }
        }
        assertNull(errors.poll())
    }

    private fun expect(bytes: ByteArray, saved: Int = 0) {
        val record = requireNotNull(writes.poll(3, SECONDS)) { "No write, errors: $errors" }
        assertArrayEquals(bytes, record.first)
        assertEquals(saved, record.second)
    }

    @Test fun providerPipelinesWholeFramesAndPreservesOrder() = pipeline(true)
    @Test fun receiverPipelinesWholeFramesAndPreservesOrder() = pipeline(false)

    private fun pipeline(host: Boolean) = blocked(host) { batcher ->
        val first = relayTcpPacket(1500)
        val tail = relayTcpPacket(942)
        val large = relayTcpPacket(16_384)
        for (packet in listOf(first, first, tail, first, large, tail)) {
            val reusable = packet.clone()
            batcher.enqueue(reusable, reusable.size)
            reusable.fill(0)
        }
        release.countDown()
        expect(first + first + tail) // 3,942 bytes before the record header and tag.
        expect(first)
        expect(large)
        expect(tail)
        assertNull(writes.poll())
    }

    @Test fun providerPacksInterleavedAcksAndDataUpToTheRecordBoundary() = blocked(true) { batcher ->
        val ack = relayTcpPacket(40, flags = 0x10)
        val data = relayTcpPacket(350)
        val tail = relayTcpPacket(42)
        repeat(10) {
            batcher.enqueue(ack, ack.size)
            batcher.enqueue(data, data.size)
        }
        batcher.enqueue(tail, tail.size)
        batcher.enqueue(ack, ack.size)
        release.countDown()
        // Ten isolated ACKs fit in one 3,942-byte batch. None are consecutive.
        expect(List(10) { ack + data }.reduce(ByteArray::plus) + tail)
        expect(ack)
    }

    @Test fun onlyTheProvidersCompletePureAckGroupsCountAsAckSavings() = blocked(true) { batcher ->
        val ack = relayTcpPacket(40, flags = 0x10)
        val acks = List(8) { ack }.reduce(ByteArray::plus)
        val syn = relayTcpPacket(40, flags = 0x12)
        val mixed = ack + syn + ack + ack + syn + ack + ack
        val relay = BluetoothRelay((acks + mixed).inputStream(), Transport.CLASSIC)
        val input = DataInputStream(relay)
        val buf = ByteArray(65535)
        repeat(6) { batcher.enqueue(buf, Frames.read(input, buf), relay) }
        assertEquals(-1, input.read())
        release.countDown()
        expect(acks, 7 * BluetoothProtocol.RECORD_OVERHEAD)
        expect(mixed, 2 * BluetoothProtocol.RECORD_OVERHEAD)
    }

    @Test fun receiverTreatsLongAckRunsAsOrdinaryPackets() = blocked(false) { batcher ->
        val ack = relayTcpPacket(40, flags = 0x10)
        repeat(9) { batcher.enqueue(ack, ack.size) }
        batcher.enqueue(idle, idle.size)
        release.countDown()
        expect(List(9) { ack }.reduce(ByteArray::plus) + idle)
    }

    @Test fun shutdownUnblocksProducerAndDiscardsFullStagingBuffer() = blocked(false) { batcher ->
        val full = relayTcpPacket(65535)
        batcher.enqueue(full, full.size)
        val started = CountDownLatch(1)
        val done = CountDownLatch(1)
        thread(isDaemon = true) {
            started.countDown()
            batcher.enqueue(idle, idle.size)
            done.countDown()
        }
        assertTrue(started.await(3, SECONDS))
        assertFalse(done.await(50, MILLISECONDS))
        batcher.close()
        assertTrue(done.await(3, SECONDS))
        release.countDown()
        assertNull(writes.poll(50, MILLISECONDS))
    }

    @Test fun inputMustBeOneCompleteIpv4PacketAndFailedWritesAreNeverRetried() {
        val fault = IOException("RFCOMM write failed")
        ClassicBatcher(false, { _, _, _, _ -> throw fault }, { errors.add(it) }).use { batcher ->
            for (bad in listOf(byteArrayOf(), idle.copyOf(99), idle + idle, idle.clone().apply { this[0] = 3 })) {
                assertThrows(IOException::class.java) { batcher.enqueue(bad, bad.size) }
            }
            assertNull(errors.poll())
            batcher.enqueue(idle, idle.size)
            assertSame(fault, errors.poll(3, SECONDS))
            batcher.enqueue(idle, idle.size)
            assertNull(errors.poll(50, MILLISECONDS))
        }
    }
}
