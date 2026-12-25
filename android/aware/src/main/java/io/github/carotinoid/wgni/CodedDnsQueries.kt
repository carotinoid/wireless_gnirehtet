package io.github.carotinoid.wgni

import java.nio.ByteBuffer

// A's sender lock serializes the peer reader (queries) and the relay reader
// (replies). This is a scheduling hint only. Never cache names or packet buffers.
internal class CodedDnsQueries(private val clock: () -> Long) {
    companion object {
        const val MAX_PACKET = 20 + 8 + 512
        private const val MAX_PENDING = 128
        private const val EXPIRE_MS = 30_000L

        // B checks the configured resolver before it flags a query. Verify
        // the envelope again here so only bounded UDP/53 can use the slot.
        fun isQuery(packet: ByteArray, size: Int) = size <= MAX_PACKET && matches(packet, size, false)

        private fun ByteArray.word(i: Int) = (this[i].toInt() and 255) * 256 + (this[i + 1].toInt() and 255)

        private fun matches(packet: ByteArray, size: Int, reply: Boolean) =
            size in 40..packet.size && packet[0].toInt() == 0x45 && packet[9].toInt() == 17 &&
                packet.word(6) and 0xbfff == 0 && (packet[30] < 0) == reply &&
                packet.word(if (reply) 20 else 22) == 53 && packet.word(2) == size &&
                packet.word(24) == size - 20
    }

    // The server port is always 53. Copy the other fields from the reusable
    // input buffer and put the two directions in the same order.
    private data class Key(val client: Int, val server: Int, val port: Short, val id: Short)
    private val pending = LinkedHashMap<Key, Long>()

    private fun key(packet: ByteArray, size: Int, reply: Boolean): Key? {
        if (!matches(packet, size, reply)) return null
        val ip = ByteBuffer.wrap(packet)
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
        return size <= MAX_PACKET && clock() - start < EXPIRE_MS
    }

    fun clear() = pending.clear()
}
