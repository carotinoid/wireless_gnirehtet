package io.github.gys0821.wgni

import android.os.Handler
import java.net.InetAddress

// A session-wide sign of DNS reachability, not a per-query timeout. Watch only
// plain UDP/53 to the selected resolvers; never keep packets or inspect names.
// 以会话为单位判断 DNS 是否可达，不对单次查询计时。
// 仅监测与所选解析器之间的明文 UDP/53 流量，不保留数据包或查看域名。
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
    // 两个传输线程都会调用此方法。必须在缓冲区复用前提取事件。
    fun observe(packet: ByteArray, size: Int, reply: Boolean) {
        if (size < 40 || packet[0] != 0x45.toByte() || packet[9] != 17.toByte()) return
        val port = if (reply) 20 else 22
        if (packet[port] != 0.toByte() || packet[port + 1] != 53.toByte()) return
        val ip = if (reply) 12 else 16
        if (!Frames.matchesAddress(packet, ip, addresses)) return
        // The QR bit is the high bit of the DNS flags, after the transaction ID.
        // QR 位是 DNS 事务 ID 后的标志字段的最高位。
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
