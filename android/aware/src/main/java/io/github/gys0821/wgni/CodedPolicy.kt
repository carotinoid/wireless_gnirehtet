package io.github.gys0821.wgni

// B's preference for one LE Coded connection. Android reports the PHY but
// does not confirm the coding actually used by either transmitter.
internal class CodedPolicy(initialRssi: Int?) {
    private companion object {
        const val STRONG_DBM = -75
        const val WEAK_DBM = -85
        const val POLL_MS = 5_000L
        const val BUSY_BYTES = 2_048L

        // Ignore unavailable readings and sentinel values such as 127 and 0.
        fun strong(rssi: Int?) = rssi != null && rssi in STRONG_DBM..-1
        fun weak(rssi: Int?) = rssi != null && rssi in -127..WEAK_DBM
    }

    var coding = if (strong(initialRssi)) 2 else 8
        private set
    var reason = when {
        strong(initialRssi) -> CodingReason.STRONG
        weak(initialRssi) -> CodingReason.WEAK
        else -> CodingReason.START
    }
        private set
    var high = false
        private set

    private var lastPoll: Long? = null
    private var previous = TrafficSample()
    private var lastBusy: Long? = null
    private var lastData: Long? = null
    private var unanswered = 0
    private var blockedSince: Long? = null
    private var weakSince: Long? = null
    private var strongSince: Long? = null
    private var progressSince: Long? = null

    fun update(now: Long, rssi: Int?, traffic: TrafficSample) {
        val interval = lastPoll?.let { now - it } ?: Long.MAX_VALUE
        val old = previous
        val reset = interval !in 0L..(2 * POLL_MS) ||
            traffic.sent < old.sent || traffic.received < old.received
        // A callback between scheduled polls must not count as another sample.
        if (!reset && interval < 4_000) return
        lastPoll = now
        previous = traffic
        if (reset) {
            // Rebase cumulative counters after sleep. A gap is evidence of
            // neither continuous activity nor a stalled transfer.
            high = false
            lastBusy = null
            lastData = null
            unanswered = 0
            blockedSince = null
            progressSince = null
            weakSince = now.takeIf { weak(rssi) }
            strongSince = now.takeIf { strong(rssi) && traffic.writeMs < POLL_MS }
            return
        }

        val sent = traffic.sent - old.sent
        val received = traffic.received - old.received
        val moved = sent > 0 || received > 0
        val busy = sent + received >= BUSY_BYTES * interval / POLL_MS
        if (moved) lastData = now
        if (busy) lastBusy = now

        // A one-way stream is valid. Only consider silence after real traffic,
        // with two new unanswered heartbeats and no progress in either direction.
        val age = traffic.peerAgeMs ?: 0L
        if (moved || traffic.pongs > old.pongs || age < 20_000) unanswered = 0
        else if (traffic.pings > old.pings) unanswered++
        val silent = !moved && unanswered >= 2 && age >= 30_000 &&
            lastData?.let { now - it <= 40_000 } == true
        val blocked = sent == 0L && traffic.writeMs >= POLL_MS
        blockedSince = if (blocked) blockedSince ?: now else null
        val stalled = silent || blockedSince?.let { now - it >= POLL_MS } == true

        // One missed read between two fresh weak samples should not hide a
        // decline. A missing sample alone never counts as evidence of loss.
        val missing = rssi == null || rssi !in -127..-1
        if (weakSince?.let { now - it > 2 * POLL_MS } == true) weakSince = null
        if (!missing) weakSince = if (weak(rssi)) weakSince ?: now else null
        val healthy = !blocked && !silent && age < 30_000
        strongSince = if (strong(rssi) && healthy) strongSince ?: now else null
        // Missing or intermittent RSSI can still allow an S2 trial after
        // sustained progress. A fresh reading below the strong threshold vetoes it.
        progressSince = if (busy && healthy && (missing || strong(rssi))) progressSince ?: (now - interval) else null

        if (coding == 2) {
            if (stalled || (weak(rssi) && weakSince?.let { now - it >= POLL_MS } == true)) {
                coding = 8
                reason = if (stalled) CodingReason.STALL else CodingReason.WEAK
            }
        } else if (strongSince?.let { now - it >= 15_000 } == true) {
            coding = 2
            reason = CodingReason.STRONG
        } else if (progressSince?.let { now - it >= 30_000 } == true) {
            coding = 2
            reason = CodingReason.RECOVERY
        }

        // Give S8 longer connection events. Keep priority through a brief
        // pause in S2 traffic, then release it to save power.
        high = coding == 2 && (busy || (high && lastBusy?.let { now - it < 10_000 } == true))
    }
}
