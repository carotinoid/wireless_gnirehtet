package io.github.gys0821.wgni

import android.os.Handler
import android.os.SystemClock
import java.net.InetAddress

internal data class DnsSample(
    val pending: Int = 0, val slow: Int = 0, val errors: Int = 0,
    val lastMs: Long? = null, val lastError: Int? = null
)

// Track plain UDP/53 on B. Only a resolver index, client port and transaction
// ID are needed for matching. Never retain packets or inspect query names.
internal class DnsMonitor(
    servers: List<InetAddress>,
    private val main: Handler,
    private val showDelay: (Boolean) -> Unit
) {
    private companion object {
        const val SLOW_MS = 8_000L
        const val EXPIRE_MS = 30_000L
        const val LIMIT = 128
    }

    private class Request(val start: Long, var warned: Boolean = false)
    private val addresses = servers.map { it.address }
    private val requests = mutableMapOf<Long, Request>()
    private var slow = 0
    private var errors = 0
    private var lastMs: Long? = null
    private var lastError: Int? = null
    private var delayed = false
    private var needsAnswer = false
    private var closed = false
    private var deadline = Long.MAX_VALUE
    private val timeout = Runnable { refresh() }

    @Synchronized fun sample() = DnsSample(requests.size, slow, errors, lastMs, lastError)

    private fun ByteArray.word(i: Int) = (this[i].toInt() and 255) * 256 + (this[i + 1].toInt() and 255)

    // Both directions reuse their packet buffers. Filter before taking the lock.
    fun observe(packet: ByteArray, size: Int, reply: Boolean) {
        if (size !in 40..packet.size || packet[0] != 0x45.toByte() || packet[9] != 17.toByte()) return
        if (packet.word(if (reply) 20 else 22) != 53 || (packet[30] < 0) != reply) return
        if (packet.word(24) != size - 20 || packet.word(6) and 0x3fff != 0) return
        val ip = if (reply) 12 else 16
        val server = addresses.indexOfFirst { addr ->
            addr.size == 4 && addr.indices.all { packet[ip + it] == addr[it] }
        }
        if (server < 0) return
        val client = packet.word(if (reply) 22 else 20)
        val key = (server.toLong() shl 32) or (client.toLong() shl 16) or packet.word(28).toLong()
        track(key, if (reply) packet[31].toInt() and 15 else null)
    }

    @Synchronized private fun track(key: Long, rcode: Int?) {
        if (closed) return
        val now = SystemClock.elapsedRealtime()
        if (rcode == null) {
            // Retransmission of the same query keeps its initial deadline.
            if (requests.size == LIMIT || key in requests) return
            requests[key] = Request(now)
            schedule(now + SLOW_MS, now)
            return
        }

        val request = requests.remove(key) ?: return
        val elapsed = now - request.start
        if (!request.warned && elapsed >= SLOW_MS) slow++
        if (elapsed >= EXPIRE_MS) return
        lastMs = elapsed
        // NXDOMAIN is a valid negative answer. SERVFAIL, REFUSED and other
        // resolver errors are evidence of a problem even if the reply was fast.
        if (rcode != 0 && rcode != 3) {
            errors++
            lastError = rcode
            if (request.warned) needsAnswer = true
        } else if (delayed) {
            needsAnswer = false
            schedule(now, now)
        }
    }

    // At most one main-thread task, regardless of DNS traffic volume.
    private fun schedule(at: Long, now: Long) {
        if (at >= deadline) return
        if (deadline != Long.MAX_VALUE) main.removeCallbacks(timeout)
        deadline = at
        main.postDelayed(timeout, (at - now).coerceAtLeast(0))
    }

    private fun refresh() {
        val warn = synchronized(this) {
            if (closed) return
            deadline = Long.MAX_VALUE
            val now = SystemClock.elapsedRealtime()
            var nextCheck = Long.MAX_VALUE
            var overdue = false
            val iterator = requests.values.iterator()
            while (iterator.hasNext()) {
                val request = iterator.next()
                val age = now - request.start
                if (!request.warned && age >= SLOW_MS) {
                    slow++
                    request.warned = true
                    needsAnswer = true
                }
                if (age >= EXPIRE_MS) {
                    iterator.remove()
                } else {
                    if (request.warned) overdue = true
                    val interval = if (request.warned) EXPIRE_MS else SLOW_MS
                    nextCheck = minOf(nextCheck, request.start + interval)
                }
            }
            schedule(nextCheck, now)
            // Expiry alone never indicates recovery. Require a matched answer
            // and wait for other overdue requests to finish or age out.
            val next = overdue || needsAnswer
            if (next == delayed) return
            delayed = next
            next
        }
        showDelay(warn)
    }

    @Synchronized fun close() {
        closed = true
        requests.clear()
        main.removeCallbacks(timeout)
    }
}
