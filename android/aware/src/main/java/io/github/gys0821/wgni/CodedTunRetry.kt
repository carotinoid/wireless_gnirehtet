package io.github.gys0821.wgni

// One per LE receiver. The relay has already advanced its TCP sequence
// number, so discarding a packet here can leave a hole in B's receive window.
// Only the peer reader waits, retaining exactly its current packet in place.
internal class CodedTunRetry(
    private val ended: () -> Boolean,
    private val clock: () -> Long = { System.nanoTime() / 1_000_000L },
    private val sleep: (Long) -> Unit = Thread::sleep
) {
    private companion object {
        val OFFSETS_MS = longArrayOf(1, 4, 12)
        const val BUDGET_MS = 24L
    }

    private var resetAt = Long.MIN_VALUE
    private var remaining = 0L
    @Volatile var recovered = 0L
        private set
    @Volatile var exhausted = 0L
        private set

    // Called only after a full-queue result. Keep UDP (including cached DNS),
    // fragments and unknown headers on the existing immediate-drop path.
    fun retry(attempt: TunnelSession.Attempt, packet: ByteArray, size: Int): Boolean {
        if (size !in 40..packet.size || packet[0].toInt() != 0x45 || packet[9].toInt() != 6 ||
            packet[6].toInt() and 0xbf != 0 || packet[7].toInt() != 0 ||
            ((packet[32].toInt() and 0xf0) shr 2) !in 20..(size - 20) ||
            Frames.completeSize(packet, 0, size) != size) return false

        val start = clock()
        if (start >= resetAt) {
            resetAt = start + 1_000
            remaining = BUDGET_MS
        }
        for (offset in OFFSETS_MS) {
            if (ended()) return false
            val now = clock()
            val wait = start + offset - now
            if (wait <= 0) continue // Skip missed slots after a late wakeup.
            if (wait > remaining) break
            sleep(wait)
            remaining -= maxOf(wait, clock() - now)
            if (ended()) return false
            // Attempt.write checks identity under the VPN lock on every try.
            // Never hold that lock while waiting or write into a new attempt.
            if (attempt.write(packet, size)) {
                recovered++
                return true
            }
        }
        exhausted++
        return false
    }
}
