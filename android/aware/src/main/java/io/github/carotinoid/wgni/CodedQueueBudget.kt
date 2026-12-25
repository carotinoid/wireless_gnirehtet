package io.github.carotinoid.wgni

// One writer samples completed CoC data writes. This is a backpressure
// signal, not an estimate of radio throughput or remote delivery. Waiting
// for the next packet (including a long idle period) is never charged.
internal class CodedQueueBudget(
    maxBytes: Int = MAX,
    minBytes: Int = MIN,
    private val adaptive: Boolean = true
) {
    private companion object {
        const val MAX = 32 * 1024
        const val MIN = 4 * 1024
    }

    private val maxLimit = maxBytes.coerceIn(2 * 1024, 128 * 1024)
    private val minLimit = minBytes.coerceIn(2 * 1024, maxLimit)

    @Volatile var limit = maxLimit
        private set
    private var volume = 0L
    private var busyMs = 0L
    private var writes = 0
    private var fastWindows = 0

    fun wrote(bytes: Int, elapsedMs: Long) {
        if (!adaptive || minLimit == maxLimit) return
        // Short, infrequent ACKs and DNS packets are poor bulk-rate samples.
        if (bytes < 768) return
        volume += bytes
        busyMs += elapsedMs.coerceIn(0L, 60_000L)
        writes++
        // A single long write may just be a scheduling pause. Cap the
        // sample volume too, since buffered writes can finish in < 1 ms.
        if (writes < 2 || (busyMs < 1_000 && volume < maxLimit)) return

        // About two seconds of pending plaintext, rounded up to a power
        // of two. The sender still admits a whole datagram when empty.
        val target = (volume * 2_000 / maxOf(busyMs, 1L)).coerceIn(minLimit.toLong(), maxLimit.toLong())
        var next = minLimit
        while (next < target && next * 2 <= maxLimit) next *= 2
        next = next.coerceIn(minLimit, maxLimit)
        // Grow slowly: a brief flush into controller buffers is not recovery.
        fastWindows = if (next > limit) fastWindows + 1 else 0
        if (next < limit) limit = next
        else if (fastWindows >= 2) {
            limit = minOf(maxLimit, limit * 2)
            fastWindows = 0
        }
        volume = 0
        busyMs = 0
        writes = 0
    }
}
