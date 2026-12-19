package io.github.gys0821.wgni

import java.nio.ByteBuffer

// A's sender lock serializes the peer reader (queries) and the relay reader
// (replies). This is a scheduling hint only. Never cache names or packet buffers.
internal class CodedDnsQueries(private val clock: () -> Long) {
    private companion object {
        const val MAX_PENDING = 128
        const val EXPIRE_MS = 30_000L
    }

    // The server port is always 53. Copy the other fields from the reusable
    // input buffer and put the two directions in the same order.
    private data class Key(val client: Int, val server: Int, val port: Short, val id: Short)
    private val pending = LinkedHashMap<Key, Long>()

    private fun key(packet: ByteArray, size: Int, reply: Boolean): Key? {
        if (size !in 40..packet.size || packet[0].toInt() != 0x45 || packet[9].toInt() != 17 ||
            packet[6].toInt() and 0xbf != 0 || packet[7].toInt() != 0 || (packet[30] < 0) != reply) return null
        val port = if (reply) 20 else 22
        if (packet[port].toInt() != 0 || packet[port + 1].toInt() != 53) return null
        val ip = ByteBuffer.wrap(packet)
        if (ip.getShort(2) != size.toShort() || ip.getShort(24) != (size - 20).toShort()) return null
        return Key(ip.getInt(if (reply) 16 else 12), ip.getInt(if (reply) 12 else 16),
            ip.getShort(if (reply) 22 else 20), ip.getShort(28))
    }

    fun observe(packet: ByteArray, size: Int) {
        val key = key(packet, size, false) ?: return
        val now = clock()
        pending.remove(key) // A retransmission refreshes its place in insertion order.
        val entries = pending.entries.iterator()
        while (entries.hasNext()) {
            val oldest = entries.next()
            if (pending.size < MAX_PENDING && now - oldest.value < EXPIRE_MS) break
            entries.remove()
        }
        pending[key] = now
    }

    // Consume a match exactly once on arrival, even if this reply is too
    // large or never gets a chance to pass data in the queue.
    fun consume(packet: ByteArray, size: Int): Boolean {
        val key = key(packet, size, true) ?: return false
        val start = pending.remove(key) ?: return false
        return clock() - start < EXPIRE_MS
    }

    fun clear() = pending.clear()
}
