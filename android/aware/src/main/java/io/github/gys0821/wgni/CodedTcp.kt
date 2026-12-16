package io.github.gys0821.wgni

// gnirehtet can return 16 KiB TCP packets. On LE Coded that can hold up
// IPv4 delivery and peer controls for seconds. Split only the relay's plain
// data packets, before framing and encryption on the A-to-B path.
internal object CodedTcp {
    const val MTU = 1500
    private const val IP = 20
    private const val HEADERS = IP + 20
    private const val TCP = 6
    private const val ACK = 0x10
    private const val PUSH_ACK = 0x18

    /**
     * Returns the number of packets sent. [send] consumes the first n bytes
     * synchronously and must not modify or retain the buffer. One scratch
     * buffer is reused across segments. Any send failure aborts the transfer.
     */
    fun forward(packet: ByteArray, size: Int, send: (ByteArray, Int) -> Unit): Int {
        require(size in 0..packet.size)
        if (size <= MTU || !eligible(packet, size)) {
            send(packet, size)
            return 1
        }

        val segment = ByteArray(MTU)
        packet.copyInto(segment, endIndex = HEADERS)
        val id = packet.word(4)
        val sequence = (packet.word(24) shl 16) or packet.word(26)
        var count = 0
        var start = HEADERS
        while (start < size) {
            val end = minOf(size, start + MTU - HEADERS)
            val length = HEADERS + (end - start)
            packet.copyInto(segment, HEADERS, start, end)

            // IP IDs wrap at 16 bits. Only payload advances the 32-bit
            // sequence number. Preserve ACK, window and the final PSH.
            segment.putWord(2, length)
            segment.putWord(4, id + count)
            val seq = sequence + (start - HEADERS)
            segment.putWord(24, seq ushr 16)
            segment.putWord(26, seq)
            segment[33] = if (end == size) packet[33] else ACK.toByte()

            segment.putWord(10, 0)
            segment.putWord(36, 0)
            segment.putWord(10, checksum(segment, 0, IP))
            segment.putWord(36, tcpChecksum(segment, length))
            send(segment, length)
            count++
            start = end
        }
        return count
    }

    private fun eligible(packet: ByteArray, size: Int): Boolean {
        if (packet[0].toInt() != 0x45 || packet.word(2) != size || packet[9].toInt() != TCP) return false
        val fragment = packet.word(6)
        if (fragment != 0 && fragment != 0x4000) return false // Only DF may be set.
        if (packet[32].toInt() != 0x50 || packet.word(38) != 0) return false
        val flags = packet[33].toInt()
        if (flags != ACK && flags != PUSH_ACK) return false
        // Never turn a corrupt packet into valid segments by recomputing its checksums.
        return checksum(packet, 0, IP) == 0 && tcpChecksum(packet, size) == 0
    }

    // The last eight IPv4 header bytes are the pseudo-header addresses.
    // Add the protocol and TCP length to complete the pseudo-header sum.
    private fun tcpChecksum(packet: ByteArray, size: Int) = checksum(packet, 12, size, TCP + size - IP)

    private fun checksum(packet: ByteArray, start: Int, end: Int, seed: Int = 0): Int {
        var sum = seed.toLong()
        var i = start
        while (i + 1 < end) {
            sum += packet.word(i)
            i += 2
        }
        if (i < end) sum += (packet[i].toInt() and 255) shl 8
        while (sum > 0xffff) sum = (sum and 0xffffL) + (sum ushr 16)
        return sum.toInt() xor 0xffff
    }

    private fun ByteArray.word(at: Int) =
        ((this[at].toInt() and 255) shl 8) or (this[at + 1].toInt() and 255)

    private fun ByteArray.putWord(at: Int, value: Int) {
        this[at] = (value ushr 8).toByte()
        this[at + 1] = value.toByte()
    }
}
