package io.github.carotinoid.wgni

import org.junit.Assert.*
import org.junit.Test

class StandbyPolicyTest {
    private val policy = StandbyPolicy()

    @Test fun codedStallsOnlyAccelerateListenerRetriesUnlessAHandoverIsRequested() {
        policy.update(0, TrafficSample(writeMs = 10_000), emptyList(), coded = true)
        assertEquals(2_000L, policy.retryMs)
        assertFalse(policy.fastDiscovery(Transport.CODED, requested = false))
        assertTrue(policy.fastDiscovery(Transport.CODED, requested = true))
        assertFalse(policy.fastDiscovery(Transport.CODED, requested = false))
        assertTrue(policy.fastDiscovery(Transport.CLASSIC, requested = false))
        assertTrue(policy.fastDiscovery(Transport.AWARE, requested = false))
        assertTrue(StandbyPolicy().fastDiscovery(Transport.CODED, requested = true))
    }

    @Test fun codedToleratesOneLongWriteButKeepsRecoveryForAStallOrLostPeer() {
        val watch = QualityWatch(coded = true)
        fun update(now: Long, sample: TrafficSample): Boolean {
            val events = watch.update(now, false, sample, null)
            return policy.update(now, sample, events, coded = true)
        }
        assertFalse(update(0, TrafficSample()))
        assertFalse(update(5_000, TrafficSample(writeMs = 5_100)))
        assertFalse(update(10_000, TrafficSample(sent = 16_384)))
        assertFalse(update(15_000, TrafficSample(sent = 16_384, writeMs = 5_000)))
        assertTrue(update(20_000, TrafficSample(sent = 16_384, writeMs = 10_000)))
        assertTrue(StandbyPolicy().update(0, TrafficSample(peerAgeMs = 30_000), emptyList(), coded = true))
    }

    @Test fun quietPeersAndUnrelatedDiagnosticsStayInReducedMode() {
        assertFalse(policy.fast)
        for (now in 0L..60_000L step 5_000L) {
            val sample = TrafficSample(filtered = now, dataAgeMs = now, peerAgeMs = now % 20_000)
            assertFalse(policy.update(now, sample, listOf(LogEvent.VPN_DROP, LogEvent.DNS_ERROR)))
        }
        assertEquals(30_000L, policy.retryMs)
    }

    @Test fun blockedWritesAndMissedHeartbeatsWorkWithoutRepeatedWarnings() {
        for (stall in listOf(TrafficSample(writeMs = 5_000), TrafficSample(peerAgeMs = 30_000))) {
            val standby = StandbyPolicy()
            assertFalse(standby.update(0, TrafficSample(writeMs = 4_999, peerAgeMs = 29_999), emptyList()))
            for (now in 5_000L..45_000L step 5_000L) {
                assertTrue(standby.update(now, stall, emptyList()))
                assertEquals(2_000L, standby.retryMs)
            }
        }
    }

    @Test fun aNewWarningRestartsTheHealthyInterval() {
        fun update(now: Long, vararg events: LogEvent) = policy.update(now, TrafficSample(), events.toList())
        assertTrue(update(0, LogEvent.WRITE_STALL))
        assertTrue(update(5_000, LogEvent.FLOW_RESUMED))
        assertTrue(update(15_000))
        assertTrue(update(20_000, LogEvent.PEER_SLOW))
        assertTrue(update(25_000))
        assertTrue(update(35_000))
        assertTrue(update(44_999))
        assertFalse(update(45_000))
        assertEquals(30_000L, policy.retryMs)
    }

    @Test fun deviceSleepCannotStandInForHealthySamples() {
        fun update(now: Long, blocked: Long = 0) = policy.update(now, TrafficSample(writeMs = blocked), emptyList())
        assertTrue(update(0, 5_000))
        assertTrue(update(5_000))
        assertTrue(update(90_000))
        assertTrue(update(100_000))
        assertFalse(update(110_000))
    }

    @Test fun oneWayTrafficKeepsStandbyFastButIdleAndResumedTrafficAllowRecovery() {
        val watch = QualityWatch()
        fun update(now: Long, sent: Long, received: Long = 0): Boolean {
            val sample = TrafficSample(sent, received)
            return policy.update(now, sample, watch.update(now, true, sample, null))
        }
        for (now in 0L..50_000L step 5_000L) {
            assertEquals(now >= 15_000, update(now, now))
        }
        for (now in 55_000L..75_000L step 5_000L) {
            assertEquals(now < 75_000, update(now, 50_000))
        }
        assertTrue(update(80_000, 51_000))
        for (now in 85_000L..105_000L step 5_000L) {
            assertEquals(now < 105_000, update(now, now, now))
        }
        assertFalse(update(110_000, 110_000, 105_000))
    }
}
