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

    private fun packet(reply: Boolean, server: InetAddress = servers.first(), id: Int = 0,
                       port: Int = 51000, rcode: Int = 0) = ByteArray(40).apply {
        this[0] = 0x45
        this[3] = 40
        this[9] = 17
        server.address.copyInto(this, if (reply) 12 else 16)
        this[if (reply) 21 else 23] = 53
        val client = if (reply) 22 else 20
        this[client] = (port shr 8).toByte()
        this[client + 1] = port.toByte()
        this[25] = 20
        this[28] = (id shr 8).toByte()
        this[29] = id.toByte()
        if (reply) this[30] = 0x80.toByte()
        this[31] = rcode.toByte()
    }

    private fun observe(packet: ByteArray) = monitor.observe(packet, packet.size, packet[30] < 0)

    @Test fun retriesKeepTheDeadlineAndUnrelatedRepliesCannotClearIt() {
        observe(packet(false))
        main.idleFor(Duration.ofSeconds(7))
        observe(packet(false))
        assertTrue(changes.isEmpty())
        main.idleFor(Duration.ofSeconds(1))
        assertEquals(listOf(true), changes)
        observe(packet(true, InetAddress.getByName("8.8.8.8")))
        observe(packet(true, servers.last()))
        observe(packet(true, id = 256))
        observe(packet(true, port = 51001))
        main.idle()
        assertEquals(DnsSample(pending = 1, slow = 1), monitor.sample())
        assertEquals(listOf(true), changes)
        observe(packet(true))
        main.idle()
        assertEquals(listOf(true, false), changes)
        assertEquals(DnsSample(slow = 1, lastMs = 8000L), monitor.sample())
    }

    @Test fun independentQueriesCanShareAnIdAndResolveInEitherOrder() {
        observe(packet(false))
        observe(packet(false, servers.last()))
        main.idleFor(Duration.ofSeconds(8))
        assertEquals(DnsSample(pending = 2, slow = 2), monitor.sample())
        observe(packet(true, servers.last()))
        main.idle()
        assertEquals(listOf(true), changes)
        assertEquals(1, monitor.sample().pending)
        observe(packet(true))
        main.idle()
        assertEquals(listOf(true, false), changes)
    }

    @Test fun matchedErrorsAreCountedButDoNotReportRecovery() {
        observe(packet(false))
        main.idleFor(Duration.ofSeconds(8))
        observe(packet(true, rcode = 2))
        observe(packet(true, rcode = 2)) // duplicate
        observe(packet(false, id = 1))
        main.idleFor(Duration.ofMillis(125))
        observe(packet(true, id = 1, rcode = 5))
        main.idle()
        assertEquals(DnsSample(slow = 1, errors = 2, lastMs = 125L, lastError = 5), monitor.sample())
        assertEquals(listOf(true), changes)
        observe(packet(false, id = 2))
        observe(packet(true, id = 2, rcode = 3))
        main.idle()
        assertEquals(listOf(true, false), changes)
        assertEquals(2, monitor.sample().errors)
    }

    @Test fun trackingIsBoundedAndExpiryAloneDoesNotReportRecovery() {
        repeat(256) { observe(packet(false, id = it)) }
        assertEquals(128, monitor.sample().pending)
        main.idleFor(Duration.ofSeconds(30))
        assertEquals(DnsSample(slow = 128), monitor.sample())
        observe(packet(true))
        main.idle()
        assertEquals(listOf(true), changes)
        observe(packet(false, id = 500))
        observe(packet(true, id = 500))
        main.idle()
        assertEquals(listOf(true, false), changes)
    }

    @Test fun unrelatedTrafficAndClosedSessionsNeverWarn() {
        val query = packet(false)
        observe(packet(false, InetAddress.getByName("8.8.8.8")))
        monitor.observe(query, 28, reply = false)
        observe(query.clone().apply { this[9] = 6 })
        observe(query.clone().apply { this[23] = 54 })
        observe(query.clone().apply { this[25] = 19 })
        observe(query.clone().apply { this[6] = 0x20 })
        main.idleFor(Duration.ofSeconds(10))
        assertTrue(changes.isEmpty())
        observe(query)
        main.idle()
        monitor.close()
        observe(query)
        main.idleFor(Duration.ofSeconds(10))
        assertTrue(changes.isEmpty())
        assertEquals(DnsSample(), monitor.sample())
    }
}
