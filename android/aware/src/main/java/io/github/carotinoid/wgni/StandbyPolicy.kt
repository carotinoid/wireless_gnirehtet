package io.github.carotinoid.wgni

// Per connection, sampled alongside QualityWatch. Only changes the cost of
// maintaining standby listeners. The receiver still chooses the transport.
internal class StandbyPolicy {
    var fast = false
        private set
    val retryMs: Long get() = if (fast) 2_000L else 30_000L

    // Keep prompt retries for failed listeners, but avoid extra Classic
    // beacon airtime while a live Coded link is struggling. An explicit
    // request (including a peer's legacy BOOST) or loss takes precedence.
    fun fastDiscovery(transport: Transport, requested: Boolean) =
        requested || (fast && transport != Transport.CODED)

    private var previous = TrafficSample()
    private var dataStalled = false
    private var lastSample: Long? = null
    private var healthySince: Long? = null

    fun update(
        now: Long, sample: TrafficSample, events: List<LogEvent>,
        coded: Boolean = false, tuning: SyncTuning = SyncTuning.DEFAULT
    ): Boolean {
        // QualityWatch reports each stall once. Keep a one-way warning active
        // while B still sends traffic, but allow an idle link to settle.
        if (sample.received > previous.received || LogEvent.FLOW_RESUMED in events) dataStalled = false
        if (LogEvent.DATA_STALL in events) dataStalled = true
        val degraded = sample.writeMs >= writeStallLimit(coded, tuning) || (sample.peerAgeMs ?: 0) >= 30_000 ||
            LogEvent.WRITE_STALL in events || LogEvent.PEER_SLOW in events ||
            LogEvent.DATA_STALL in events || (dataStalled && sample.sent > previous.sent)
        previous = sample

        // The normal poll is every five seconds. Sleep or a missed stretch
        // of polls is not evidence of sustained recovery.
        val gap = lastSample?.let { now - it }
        lastSample = now
        if (degraded) {
            fast = true
            healthySince = null
        } else if (fast) {
            val since = healthySince
            if (since == null || gap == null || gap !in 0L..10_000L) healthySince = now
            else if (now - since >= 20_000) fast = false
        }
        return fast
    }
}
