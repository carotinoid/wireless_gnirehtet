package io.github.gys0821.wgni

import java.io.DataInputStream
import java.io.DataOutputStream
import java.io.FilterOutputStream
import java.net.InetAddress
import java.net.ServerSocket
import java.net.Socket
import java.nio.ByteBuffer
import java.util.concurrent.CountDownLatch
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.Semaphore
import java.util.concurrent.TimeUnit.SECONDS
import java.util.concurrent.atomic.AtomicLong
import org.junit.Assert.*
import org.junit.Test

class CodedAckTransferTest {
    // Hold the first data record and then the overtaking ACK inside WGB2's
    // socket write. The reader can enqueue more packets during either write.
    private class Gate(socket: Socket) : FilterOutputStream(socket.getOutputStream()) {
        val stream = PeerStream(socket, socket.getInputStream(), this)
        private val entered = LinkedBlockingQueue<Int>()
        private val resume = Semaphore(0)
        @Volatile var remaining = 0

        override fun write(b: ByteArray, off: Int, len: Int) {
            if (remaining > 0) {
                remaining--
                entered.add(len)
                check(resume.tryAcquire(5, SECONDS))
            }
            out.write(b, off, len)
        }

        fun expect(packet: ByteArray) =
            assertEquals(packet.size + BluetoothProtocol.RECORD_OVERHEAD, entered.poll(3, SECONDS))

        fun release() = resume.release()
    }

    private fun await(condition: () -> Boolean) {
        val deadline = System.nanoTime() + SECONDS.toNanos(3)
        while (!condition()) {
            assertTrue("Timed out waiting for the Coded sender", System.nanoTime() < deadline)
            Thread.sleep(1)
        }
    }

    @Test fun uploadAckOvertakesAnUnrelatedDownloadBetweenSegments() = exchange(fromRelay = true)
    @Test fun downloadAckOvertakesAnUnrelatedQueuedUpload() = exchange(fromRelay = false)

    @Test fun configuredDnsPassesQueuedUploadsAndRetriesOnlyAfterWrite() {
        val now = AtomicLong()
        val cache = DnsCache(listOf(InetAddress.getByName("8.8.8.8")), now::get)
        exchange(false, cache) { sender, gate, relay, tun ->
            val data = sealRelayPacket(relayTcpPacket(1500).apply {
                ByteBuffer.wrap(this).putInt(12, 0x0a000002).putInt(16, 0xcb007105.toInt())
            })
            val other = codedDnsPacket(false).apply { ByteBuffer.wrap(this).putInt(16, 0x01010101) }
            val query = codedDnsPacket(false)
            val retry = codedDnsPacket(false, 0x1235)
            val input = DataInputStream(relay.getInputStream())
            fun expect(packet: ByteArray) = assertArrayEquals(packet, ByteArray(packet.size).also(input::readFully))

            gate.remaining = 2
            tun.send(data)
            gate.expect(data)
            tun.send(data)
            tun.send(other)
            tun.send(query)
            await { sender.pendingCodedPackets() == 3 }
            gate.release()
            gate.expect(query)
            // B has attempted a write but the record is still blocked.
            now.set(9_000)
            tun.send(retry)
            await { cache.coalesced == 1L }
            gate.release()
            listOf(data, query, data, other).forEach(::expect)
            // The later ordinary packet fences completion of the query.
            now.addAndGet(6_000)
            tun.send(retry)
            expect(retry)
            tun.dropNext = 1
            val reply = codedDnsPacket(true)
            relay.getOutputStream().write(reply)
            assertArrayEquals(reply, tun.incoming.poll(3, SECONDS))
            val copy = requireNotNull(tun.incoming.poll(3, SECONDS))
            assertEquals(0x1235, ByteBuffer.wrap(copy).getShort(28).toInt())
            assertEquals(0L, sender.sample().dropped)
            assertTrue(tun.incoming.isEmpty())
        }
    }

    @Test fun matchedDnsAndSynAckPassDataOnEncryptedStream() = exchange(true) { sender, gate, relay, tun ->
        val body = relayTcpPacket(40 + 3 * 1460)
        val parts = mutableListOf<ByteArray>()
        CodedTcp().forward(body, body.size) { buf, n -> parts.add(buf.copyOf(n)) }
        gate.remaining = 1
        relay.getOutputStream().write(body)
        gate.expect(parts.first())

        val query = codedDnsPacket(false)
        tun.send(query)
        val input = DataInputStream(relay.getInputStream())
        assertArrayEquals(query, ByteArray(query.size).also(input::readFully))
        val reply = codedDnsPacket(true)
        val synAck = sealRelayPacket(relayTcpPacket(40, flags = 0x12).apply {
            ByteBuffer.wrap(this).putShort(20, 444)
        })
        relay.getOutputStream().write(reply + synAck)
        await { sender.pendingCodedPackets() == 2 }
        gate.release()

        for (packet in listOf(parts[0], reply, parts[1], synAck, parts[2])) {
            assertArrayEquals(packet, tun.incoming.poll(3, SECONDS))
        }
        assertNull(sender.sample().ackDelay)
    }

    private fun exchange(fromRelay: Boolean, cache: DnsCache? = null, verify: (Transfer, Gate, Socket, TestTun) -> Unit =
        { sender, gate, relay, tun -> checkOrder(sender, gate, relay, tun, fromRelay) }) {
        val local = InetAddress.getByName("127.0.0.1")
        val code = "ABCDEFGHJKLMNPQR"
        val tun = TestTun()
        val active = CountDownLatch(2)
        val errors = LinkedBlockingQueue<Fault>()
        val failure: (Fault, Exception?) -> Unit = { fault, _ -> errors.add(fault) }
        fun transfer(session: TunnelSession? = null) = Transfer(
            protect = { true }, establish = { null }, active = active::countDown, failure = failure,
            enhanced = true, window = 15L, tunnel = session, dnsCache = if (session != null) cache else null
        )
        TunnelSession(failure).use { session ->
            session.attempt().use { it.attach({ tun }) { _, _ -> } }
            ServerSocket(0, 2, local).use { server ->
                server.soTimeout = 3000
                transfer().use { host ->
                    transfer(session).use { guest ->
                        val b = Gate(Socket(local, server.localPort))
                        val a = Gate(server.accept())
                        guest.bluetooth(b.stream, false, Transport.CODED, code, true)
                        host.bluetooth(a.stream, true, Transport.CODED, code, true, server.localPort)
                        server.accept().use { relay ->
                            relay.soTimeout = 3000
                            DataOutputStream(relay.getOutputStream()).writeInt(1)
                            assertTrue(active.await(3, SECONDS))
                            if (fromRelay) verify(host, a, relay, tun)
                            else verify(guest, b, relay, tun)
                            assertNull((if (fromRelay) guest else host).sample().ackDelay)
                            assertTrue(errors.toString(), errors.isEmpty())
                        }
                    }
                }
            }
        }
    }

    private fun checkOrder(sender: Transfer, gate: Gate, relay: Socket, tun: TestTun, fromRelay: Boolean) {
        val input = DataInputStream(relay.getInputStream())
        val buf = ByteArray(65535)
        fun receive() = if (fromRelay) tun.incoming.poll(3, SECONDS)
            else buf.copyOf(Frames.read(input, buf))
        fun send(packet: ByteArray) {
            if (fromRelay) relay.getOutputStream().write(packet) else tun.send(packet)
        }

        // Swap addresses and ports for packets originating from B's TUN.
        fun orient(ip: ByteArray) = if (fromRelay) ip else ip.clone().also {
            ip.copyInto(it, 12, 16, 20)
            ip.copyInto(it, 16, 12, 16)
            ip.copyInto(it, 20, 22, 24)
            ip.copyInto(it, 22, 20, 22)
        }
        val body = relayTcpPacket(if (fromRelay) 16_384 else 40 + 3 * 1460)
        val segments = mutableListOf<ByteArray>()
        CodedTcp().forward(body, body.size) { part, size -> segments.add(orient(part.copyOf(size))) }
        assertEquals(if (fromRelay) 12 else 3, segments.size)
        val other = orient(ack(444, 0))
        val same = orient(ack(443, body.size - 40))

        gate.remaining = 2
        send(if (fromRelay) body else segments.first())
        gate.expect(segments.first())
        if (!fromRelay) segments.drop(1).forEach(::send)
        send(other)
        val queued = if (fromRelay) 1 else segments.size
        await { sender.pendingCodedPackets() == queued }
        gate.release()
        assertArrayEquals(segments.first(), receive())

        gate.expect(other)
        send(same)
        // On B the second upload packet is now held by the writer. On
        // A the original download is still active between two segments.
        val waiting = if (fromRelay) 1 else segments.size - 1
        await { sender.pendingCodedPackets() == waiting && sender.sample().writeMs >= 3 }
        assertNull(sender.sample().ackDelay)
        gate.release()
        assertArrayEquals(other, receive())
        for (part in segments.drop(1)) assertArrayEquals(part, receive())
        assertArrayEquals(same, receive())
        await { sender.sample().ackDelay?.count == 2L }
        val delay = requireNotNull(sender.sample().ackDelay)
        assertEquals(1L, delay.prioritized)
        assertTrue(delay.maxMs >= 2)
        assertEquals(delay.maxMs, delay.p95Ms)
        assertEquals(delay.maxMs, delay.p99Ms)
    }

    // SEQ follows all previously generated bytes, including a wrap at 2^32.
    private fun ack(port: Short, payload: Int) = sealRelayPacket(relayTcpPacket(40, flags = 0x10).apply {
        val tcp = ByteBuffer.wrap(this)
        tcp.putShort(20, port).putInt(24, tcp.getInt(24) + payload)
    })
}
