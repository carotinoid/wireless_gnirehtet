package io.github.carotinoid.wgni

// One large UDP datagram on a Coded connection can occupy more than
// one five-second sample. Avoid boosting scans on the very same radio
// until a blocked write spans a second interval. Peer deadlines stay fixed.
internal fun writeStallLimit(coded: Boolean, tuning: SyncTuning = SyncTuning.DEFAULT) =
    (if (coded) tuning.codedWriteStallSec else tuning.writeStallSec) * 1_000L

// Per attempt. Observe existing traffic only. A quiet connection is normal, as
// are policy-filtered packets. A one-way stream is evidence, not proof of loss.
internal class QualityWatch(
    private val coded: Boolean = false,
    private val tuning: SyncTuning = SyncTuning.DEFAULT
) {
    private var baseline = TrafficSample()
    private var drops = 0L
    private var lastPoll: Long? = null
    private var rate: TransferRate? = null
    fun recentRate(now: Long) = rate?.takeIf { now - (lastPoll ?: now) <= 10_000 }
    private var oneWaySince: Long? = null
    private var dnsErrors = 0
    private var lastDrop: Long? = null
    private var lastDnsError: Long? = null
    private var warnings = emptySet<LogEvent>()

    fun update(now: Long, receiver: Boolean, sample: TrafficSample, dns: DnsSample?): List<LogEvent> {
        val changes = mutableListOf<LogEvent>()
        if (sample.dropped > drops) {
            if (lastDrop == null || now - lastDrop!! >= 30_000) changes.add(LogEvent.VPN_DROP)
            drops = sample.dropped
            lastDrop = now
        }
        if (dns != null && dns.errors > dnsErrors) {
            if (lastDnsError == null || now - lastDnsError!! >= 30_000) changes.add(LogEvent.DNS_ERROR)
            lastDnsError = now
            dnsErrors = dns.errors
        }

        val incoming = sample.received > baseline.received
        if (incoming) oneWaySince = null
        // Only advance the one-way window on regular samples, never on a burst
        // of callbacks. A long sleep cannot be counted as continuous traffic.
        val interval = lastPoll?.let { now - it }
        if (interval == null || interval >= 5_000) {
            rate = if (interval == null || interval > 10_000) null else TransferRate(
                (sample.sent - baseline.sent) * 1000 / interval,
                (sample.received - baseline.received) * 1000 / interval
            )
            if (!receiver || incoming || sample.sent == baseline.sent || rate == null) {
                oneWaySince = null
            } else if (oneWaySince == null) oneWaySince = lastPoll
            lastPoll = now
            baseline = sample
        }
        val next = buildSet {
            if (sample.writeMs >= writeStallLimit(coded, tuning)) add(LogEvent.WRITE_STALL)
            if ((sample.peerAgeMs ?: 0) >= 30_000) add(LogEvent.PEER_SLOW)
            if (oneWaySince?.let { now - it >= 15_000 } == true ||
                (!incoming && LogEvent.DATA_STALL in warnings)) add(LogEvent.DATA_STALL)
        }
        changes.addAll(next - warnings)
        if (warnings.isNotEmpty() && next.isEmpty()) changes.add(LogEvent.FLOW_RESUMED)
        warnings = next
        return changes
    }
}
