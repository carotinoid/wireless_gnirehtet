package io.github.gys0821.wgni

import java.io.IOException
import java.util.concurrent.CountDownLatch
import java.util.concurrent.FutureTask
import java.util.concurrent.TimeUnit.SECONDS
import kotlin.concurrent.thread
import org.junit.Assert.*
import org.junit.Test

class CodedTunRetryTest {
    private val tun = TestTun()
    private val packet = relayTcpPacket(1_500)
    private var now = 0L
    private var stopped = false
    private val waits = mutableListOf<Long>()
    private fun policy(onWake: () -> Unit = {}) = CodedTunRetry({ stopped }, { now }) {
        now += it
        waits.add(now)
        onWake()
    }

    @Test fun boundedWaitsRecoverTheSamePacketAndResetAfterOneSecond() {
        val policy = policy()
        TunnelSession { _, _ -> fail() }.use { session ->
            val attempt = session.attempt()
            attempt.attach({ tun }) { _, _ -> }
            // The initial EAGAIN has already happened when retry() runs.
            tun.dropNext = 2
            assertTrue(policy.retry(attempt, packet, packet.size))
            assertEquals(listOf(1L, 4L, 12L), waits)
            assertArrayEquals(packet, tun.incoming.poll())
            assertEquals(1L, policy.recovered)

            tun.dropNext = 3
            assertFalse(policy.retry(attempt, packet, packet.size))
            assertEquals(24L, now)
            now = 999
            assertFalse(policy.retry(attempt, packet, packet.size))
            assertEquals(999L, now)
            assertTrue(tun.incoming.isEmpty())
            assertEquals(2L, policy.exhausted)
            now = 1_000
            assertTrue(policy.retry(attempt, packet, packet.size))
            assertEquals(1_001L, now)
            assertArrayEquals(packet, tun.incoming.poll())
            assertEquals(2L, policy.recovered)
        }
    }

    @Test fun skippedSlotsAndOversleepDoNotTriggerARetryBurst() {
        val policy = policy { now += 25 }
        TunnelSession { _, _ -> fail() }.use { session ->
            val attempt = session.attempt()
            attempt.attach({ tun }) { _, _ -> }
            tun.dropNext = 1
            repeat(2) { assertFalse(policy.retry(attempt, packet, packet.size)) }
            assertEquals(listOf(1L), waits)
            assertTrue(tun.incoming.isEmpty())
        }
    }

    @Test fun skipsNonTcpAndFragmentsAndAbortsOnStopOrWriteError() {
        val policy = policy { stopped = true }
        TunnelSession { _, _ -> fail() }.use { session ->
            val attempt = session.attempt()
            attempt.attach({ tun }) { _, _ -> }
            for ((index, value) in listOf(9 to 17, 6 to 0x20, 7 to 1, 32 to 0x40, 0 to 0x46)) {
                val bad = packet.clone().apply { this[index] = value.toByte() }
                assertFalse(policy.retry(attempt, bad, bad.size))
            }
            assertTrue(waits.isEmpty())
            assertFalse(policy.retry(attempt, packet, packet.size))
            assertEquals(listOf(1L), waits)
            assertTrue(tun.incoming.isEmpty())
            assertEquals(0L, policy.exhausted)
        }
        stopped = false
        val failing = object : TunDevice by TestTun() {
            override fun write(packet: ByteArray, size: Int): Boolean = throw IOException("Partial VPN packet")
        }
        TunnelSession { _, _ -> fail() }.use { session ->
            val attempt = session.attempt()
            attempt.attach({ failing }) { _, _ -> }
            assertThrows(IOException::class.java) { policy().retry(attempt, packet, packet.size) }
            assertEquals(listOf(1L, 2L), waits)
        }
    }

    @Test fun handoverDuringSleepCannotBlockOrReplayIntoReplacement() {
        val waiting = CountDownLatch(1)
        val resume = CountDownLatch(1)
        val policy = policy {
            waiting.countDown()
            check(resume.await(3, SECONDS))
        }
        TunnelSession { _, _ -> fail() }.use { session ->
            val first = session.attempt()
            first.attach({ tun }) { _, _ -> }
            val task = FutureTask {
                assertThrows(IOException::class.java) { policy.retry(first, packet, packet.size) }
            }
            thread { task.run() }
            try {
                assertTrue(waiting.await(3, SECONDS))
                session.disconnect()
                session.attempt().attach({ error("replacement must reuse TUN") }) { _, _ -> }
            } finally {
                resume.countDown()
            }
            task.get(3, SECONDS)
            assertTrue(tun.incoming.isEmpty())
        }
    }
}
