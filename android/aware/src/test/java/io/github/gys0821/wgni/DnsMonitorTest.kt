package io.github.gys0821.wgni

import android.os.Handler
import android.os.Looper
import java.net.InetAddress
import java.time.Duration
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class DnsMonitorTest {
    private val main get() = shadowOf(Looper.getMainLooper())
    private val changes = mutableListOf<Boolean>()
    private val servers = DnsPreset.CLOUDFLARE.servers.map { InetAddress.getByName(it) }
    private val monitor = DnsMonitor(servers, Handler(Looper.getMainLooper())) { changes.add(it) }

    private fun packet(reply: Boolean, server: InetAddress) = ByteArray(40).apply {
        this[0] = 0x45
        this[3] = 40
        this[9] = 17
        server.address.copyInto(this, if (reply) 12 else 16)
        this[if (reply) 21 else 23] = 53
        this[25] = 20
        if (reply) this[30] = 0x80.toByte()
    }

    @Test fun retriesDoNotPostponeNoticeAndEitherServerCanClearIt() {
        val query = packet(false, servers.first())
        monitor.observe(query, query.size, reply = false)
        main.idleFor(Duration.ofSeconds(7))
        monitor.observe(query, query.size, reply = false)
        val other = packet(true, InetAddress.getByName("8.8.8.8"))
        monitor.observe(other, other.size, reply = true)
        assertTrue(changes.isEmpty())
        main.idleFor(Duration.ofSeconds(1))
        assertEquals(listOf(true), changes)
        val answer = packet(true, servers.last())
        monitor.observe(answer, answer.size, reply = true)
        main.idle()
        assertEquals(listOf(true, false), changes)
        monitor.observe(query, query.size, reply = false)
        monitor.observe(answer, answer.size, reply = true)
        main.idleFor(Duration.ofSeconds(9))
        assertEquals(listOf(true, false), changes)
    }

    @Test fun unrelatedTrafficAndClosedSessionsNeverWarn() {
        val query = packet(false, servers.first())
        val other = packet(false, InetAddress.getByName("8.8.8.8"))
        monitor.observe(other, other.size, reply = false)
        monitor.observe(query, 28, reply = false)
        monitor.observe(query.clone().apply { this[9] = 6 }, query.size, reply = false)
        monitor.observe(query.clone().apply { this[23] = 54 }, query.size, reply = false)
        main.idleFor(Duration.ofSeconds(10))
        assertTrue(changes.isEmpty())
        monitor.observe(query, query.size, reply = false)
        main.idle()
        monitor.close()
        monitor.observe(query, query.size, reply = false)
        main.idleFor(Duration.ofSeconds(10))
        assertTrue(changes.isEmpty())
    }
}
