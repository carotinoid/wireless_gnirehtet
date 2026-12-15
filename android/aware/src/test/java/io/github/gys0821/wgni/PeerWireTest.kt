package io.github.gys0821.wgni

import java.io.EOFException
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.net.Socket
import java.util.PriorityQueue
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.ScheduledFuture
import java.util.concurrent.ScheduledThreadPoolExecutor
import java.util.concurrent.TimeUnit
import java.util.concurrent.TimeUnit.SECONDS
import org.junit.Assert.*
import org.junit.Test

class PeerWireTest {
    // Advance directly to the wake-up time. The watchdog never uses wall time in these tests.
    private class Timer : ScheduledThreadPoolExecutor(1) {
        var now = 0L
        private val checks = PriorityQueue<Pair<Long, Runnable>>(compareBy { it.first })

        override fun schedule(command: Runnable, delay: Long, unit: TimeUnit): ScheduledFuture<*> {
            if (delay == 0L) return super.schedule(command, delay, unit)
            checks.add(now + unit.toMillis(delay) to command)
            return super.schedule(command, 1, TimeUnit.DAYS)
        }

        fun advance(ms: Long) {
            now += ms
            while (!isShutdown) {
                val due = checks.peek()?.first ?: break
                if (due > now) break
                checks.remove().second.run()
            }
        }
    }

    private class Peer(data: ByteArray = byteArrayOf()) : Socket() {
        val timer = Timer()
        val events = LinkedBlockingQueue<String>()
        val sent = LinkedBlockingQueue<ByteArray>()
        val closed = CountDownLatch(1)
        val input = data.inputStream()
        var output: OutputStream = object : OutputStream() {
            override fun write(b: Int) { sent.add(byteArrayOf(b.toByte())) }
            override fun write(b: ByteArray, off: Int, len: Int) { sent.add(b.copyOfRange(off, off + len)) }
        }

        override fun getInputStream(): InputStream = input
        override fun getOutputStream(): OutputStream = output
        override fun close() = closed.countDown()
        fun wire(onLate: () -> Unit = {}) =
            PeerWire(PeerStream(this), { events.add("timeout") }, { events.add("error") }, { timer.now }, timer, onLate)
        fun expect(vararg bytes: Byte) = assertArrayEquals(bytes, sent.poll(3, SECONDS))
    }

    private fun packet(n: Int = 28) = ByteArray(n).apply {
        this[0] = 0x45
        this[2] = (n ushr 8).toByte()
        this[3] = n.toByte()
        this[9] = 17
        this[24] = ((n - 20) ushr 8).toByte()
        this[25] = (n - 20).toByte()
        // Control values inside ordinary payload/header fields must be preserved.
        this[16] = 1
        this[17] = 2
        this[18] = 3
    }

    @Test fun controlsStayBetweenCompletePacketsAndExplicitStopIsDistinctFromEof() {
        val small = packet()
        val large = packet(65535)
        val peer = Peer(byteArrayOf(1) + small + byteArrayOf(2) + large + byteArrayOf(3))
        peer.wire().use { wire ->
            wire.start()
            val buf = ByteArray(65535)
            assertEquals(small.size, wire.read(buf))
            assertArrayEquals(small, buf.copyOf(small.size))
            peer.expect(2)
            assertEquals(large.size, wire.read(buf))
            assertArrayEquals(large, buf)
            wire.write(buf, large.size)
            assertArrayEquals(large, peer.sent.poll(3, SECONDS))
            assertEquals(-1, wire.read(buf))
            peer.timer.advance(120_000)
            assertTrue(peer.events.isEmpty())
            assertTrue(peer.sent.isEmpty())
        }
        for (broken in listOf(byteArrayOf(), small.copyOf(19), small.copyOf(27))) {
            Peer(broken).wire().use { wire ->
                assertThrows(EOFException::class.java) { wire.read(ByteArray(40)) }
            }
        }
    }

    @Test fun rejectsUnknownControlBadHeaderAndPartialOrConcatenatedWrites() {
        for (invalid in listOf(byteArrayOf(4), packet().apply { this[0] = 0x4f },
            packet().apply { this[3] = 0 })) {
            Peer(invalid).wire().use { wire ->
                assertThrows(IOException::class.java) { wire.read(ByteArray(40)) }
            }
        }
        val peer = Peer()
        peer.wire().use { wire ->
            for (invalid in listOf(byteArrayOf(3), packet().copyOf(27), packet() + packet())) {
                assertThrows(IOException::class.java) { wire.write(invalid, invalid.size) }
            }
            assertTrue(peer.sent.isEmpty())
        }
    }

    @Test fun inboundDataResetsMissesWhileOutgoingTrafficCannotHideALostPeer() {
        val packet = packet()
        val peer = Peer(packet + packet)
        peer.wire().use { wire ->
            wire.start()
            peer.timer.advance(19_000)
            assertEquals(19_000L, wire.lastResponseMs())
            assertEquals(packet.size, wire.read(ByteArray(40)))
            assertEquals(0L, wire.lastResponseMs())
            peer.timer.advance(19_999)
            assertTrue(peer.sent.isEmpty())
            peer.timer.advance(1)
            peer.expect(1)
            peer.timer.advance(10_000)
            peer.expect(1)
            wire.read(ByteArray(40))
            peer.timer.advance(20_000)
            peer.expect(1)
            repeat(2) {
                wire.write(packet, packet.size)
                assertArrayEquals(packet, peer.sent.poll(3, SECONDS))
                peer.timer.advance(10_000)
                peer.expect(1)
            }
            peer.timer.advance(9_999)
            assertTrue(peer.events.isEmpty())
            peer.timer.advance(1)
            assertEquals("timeout", peer.events.poll())
            assertEquals(50_000L, wire.lastResponseMs())
            assertTrue(peer.closed.await(3, SECONDS))
        }
    }

    @Test fun delayedWakeupsCountAtMostOneMissAndPongRefreshesTheClock() {
        val peer = Peer(byteArrayOf(2))
        peer.wire().use { wire ->
            wire.start()
            repeat(3) {
                peer.timer.advance(600_000)
                peer.expect(1)
                assertTrue(peer.events.isEmpty())
            }
            // PONG is consumed. The following EOF comes from the test stream.
            assertThrows(EOFException::class.java) { wire.read(ByteArray(40)) }
            assertEquals(0L, wire.lastResponseMs())
            peer.timer.advance(10_000)
            assertTrue(peer.events.isEmpty())
            peer.timer.advance(10_000)
            peer.expect(1)
        }
    }

    @Test fun lateNotificationIsPerQuietSpellAndCountersMeasureActualControls() {
        val packet = packet()
        val peer = Peer(byteArrayOf(2) + packet)
        var warnings = 0
        peer.wire { warnings++ }.use { wire ->
            wire.start()
            peer.timer.advance(20_000)
            peer.expect(1)
            assertEquals(0, warnings)
            repeat(2) {
                peer.timer.advance(10_000)
                peer.expect(1)
                assertEquals(1, warnings)
            }
            // Serialize with the writer so the last PING has completed.
            wire.write(packet, packet.size)
            assertArrayEquals(packet, peer.sent.poll(3, SECONDS))
            assertEquals(3, wire.pings)
            assertEquals(0, wire.pongs)
            wire.read(ByteArray(40))
            assertEquals(1, wire.pongs)
            peer.timer.advance(20_000)
            peer.expect(1)
            peer.timer.advance(10_000)
            assertEquals(2, warnings)
        }
    }

    @Test fun stopAllowsInFlightUploadsDuringGraceEvenIfCloseFollowsImmediately() {
        val peer = Peer()
        peer.wire().use { wire ->
            wire.start()
            wire.requestStop()
            wire.requestStop()
        }
        peer.expect(3)
        peer.timer.advance(299)
        assertEquals(1L, peer.closed.count)
        peer.timer.advance(1)
        assertTrue(peer.closed.await(3, SECONDS))
        assertTrue(peer.sent.isEmpty())
        assertTrue(peer.events.isEmpty())
    }

    @Test fun failedStopWriteClosesImmediatelyWithoutReportingTransportFailure() {
        val peer = Peer()
        peer.output = object : OutputStream() {
            override fun write(b: Int) { throw IOException("closed") }
        }
        peer.wire().use { it.requestStop() }
        assertTrue(peer.closed.await(3, SECONDS))
        assertTrue(peer.events.isEmpty())
    }

    @Test fun blockedPacketCannotPreventHeartbeatExpiryOrBoundedStop() {
        for (stop in listOf(false, true)) {
            val peer = Peer()
            val blocked = CountDownLatch(1)
            peer.output = object : OutputStream() {
                override fun write(b: Int) { throw AssertionError("Interleaved control byte") }
                override fun write(b: ByteArray, off: Int, len: Int) {
                    blocked.countDown()
                    assertTrue(peer.closed.await(3, SECONDS))
                }
            }
            val sender = Executors.newSingleThreadExecutor()
            try {
                peer.wire().use { wire ->
                    wire.start()
                    val write = sender.submit { wire.write(packet(), 28) }
                    assertTrue(blocked.await(3, SECONDS))
                    peer.timer.advance(20_000)
                    if (stop) {
                        wire.requestStop()
                        wire.close()
                        peer.timer.advance(300)
                        assertTrue(peer.events.isEmpty())
                    } else {
                        repeat(3) { peer.timer.advance(10_000) }
                        assertEquals("timeout", peer.events.poll())
                        assertEquals(0, wire.pings)
                        assertEquals(0, wire.pongs)
                    }
                    write.get(3, SECONDS)
                    assertTrue(peer.closed.await(3, SECONDS))
                }
            } finally {
                sender.shutdownNow()
            }
        }
    }
}
