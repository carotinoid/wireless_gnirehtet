package io.github.carotinoid.wgni

import java.io.BufferedInputStream
import java.io.InputStream

// Only the relay reader uses this buffer, after the four-byte client ID.
// Reading the IPv4 header can also fetch the body and subsequent packets
// from the loopback socket. Never wait for another ACK to fill a record.
internal class BluetoothRelay(
    input: InputStream,
    transport: Transport,
    tuning: SyncTuning = SyncTuning.DEFAULT
) : BufferedInputStream(input, 16_384) {
    private val coded = transport == Transport.CODED
    private val cleanTuning = tuning.sanitized()
    private val maxBytes = when (transport) {
        Transport.CLASSIC -> cleanTuning.classicAckGroupMax * ACK_SIZE
        Transport.CODED -> cleanTuning.codedAckGroupMax * ACK_SIZE
        else -> error("Bluetooth relay required")
    }

    fun appendAcks(packet: ByteArray, size: Int): Int {
        // A receiver must authenticate the entire record before exposing
        // its first ACK. On the slower link send a leading ACK immediately
        // when it starts a fresh buffer or straddles a refill.
        if (coded && pos <= ACK_SIZE) return size
        if (size != ACK_SIZE || count - pos < ACK_SIZE || packet.size < 2 * ACK_SIZE || !isAck(packet, 0)) return size
        val limit = minOf(maxBytes, packet.size)
        var end = size
        // count - pos is entirely in memory. available() would also include
        // kernel estimates, which are unsafe for a speculative readFully().
        while (end + ACK_SIZE <= limit && count - pos >= ACK_SIZE && isAck(buf, pos)) {
            // A Coded group is scheduled as one unit, so all its ACKs
            // must have the same ordering dependencies.
            if (coded && !sameFlow(packet, buf, pos)) break
            buf.copyInto(packet, end, pos, pos + ACK_SIZE)
            pos += ACK_SIZE
            end += ACK_SIZE
        }
        return end
    }

    companion object {
        const val ACK_SIZE = 40
        const val CLASSIC_ACK_LIMIT = 8 * ACK_SIZE

        // Both packets are TCP or UDP over ordinary IPv4. Compare protocol,
        // addresses and both ports without hashing or allocation.
        fun sameFlow(a: ByteArray, b: ByteArray, offset: Int = 0): Boolean {
            if (a[9] != b[offset + 9]) return false
            for (i in 12..23) if (a[i] != b[offset + i]) return false
            return true
        }

        // Plain IPv4 + TCP ACK emitted by gnirehtet, no payload, options or
        // fragmentation. Keep every ACK, including duplicates and window updates.
        fun isAck(b: ByteArray, i: Int) =
            b[i].toInt() == 0x45 && b[i + 2].toInt() == 0 && b[i + 3].toInt() == ACK_SIZE &&
                b[i + 6].toInt() and 0xbf == 0 && b[i + 7].toInt() == 0 && b[i + 9].toInt() == 6 &&
                b[i + 32].toInt() == 0x50 && b[i + 33].toInt() == 0x10
    }
}
