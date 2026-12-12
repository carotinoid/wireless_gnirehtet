package io.github.gys0821.wgni

import android.os.Handler
import java.net.InetAddress

// A session-wide sign of DNS reachability, not a per-query timeout. Watch only
// plain UDP/53 to the selected resolvers; never keep packets or inspect names.
internal class DnsMonitor(
    servers: List<InetAddress>,
    private val main: Handler,
    private val showDelay: (Boolean) -> Unit
) {
    val addresses = servers.map { it.address }
    private var waiting = false
    private var delayed = false
    private var closed = false
    private val timeout = Runnable {
        delayed = true
        showDelay(true)
    }

    // Called on both transfer threads. Extract the event before the buffer is reused.
    fun observe(packet: ByteArray, size: Int, reply: Boolean) {
        if (size < 40 || packet[0] != 0x45.toByte() || packet[9] != 17.toByte()) return
        val port = if (reply) 20 else 22
        if (packet[port] != 0.toByte() || packet[port + 1] != 53.toByte()) return
        val ip = if (reply) 12 else 16
        if (!Frames.matchesAddress(packet, ip, addresses)) return
        // The QR bit is the high bit of the DNS flags, after the transaction ID.
        if ((packet[30] < 0) != reply) return
        main.post {
            if (closed) return@post
            if (reply) {
                main.removeCallbacks(timeout)
                waiting = false
                if (delayed) showDelay(false)
                delayed = false
            } else if (!waiting) {
                waiting = true
                main.postDelayed(timeout, 8_000L)
            }
        }
    }

    fun close() {
        closed = true
        main.removeCallbacks(timeout)
    }
}
