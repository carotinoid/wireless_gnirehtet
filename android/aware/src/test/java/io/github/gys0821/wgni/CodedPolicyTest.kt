package io.github.gys0821.wgni

import org.junit.Assert.*
import org.junit.Test

class CodedPolicyTest {
    @Test fun onlyTwoRecentWeakReadingsCanBridgeAMissingSample() {
        fun result(vararg samples: Int?): Int {
            val policy = CodedPolicy(-60)
            samples.forEachIndexed { i, rssi -> policy.update(i * 5_000L, rssi, TrafficSample()) }
            return policy.coding
        }
        assertEquals(2, result(-90, null))
        assertEquals(2, result(-90, null, null, -90))
        assertEquals(2, result(-90, -84, -90))
        assertEquals(8, result(-90, null, -90))
        assertEquals(8, result(-90, 127, -88))
    }

    @Test fun discoveryFavorsRangeUnlessSignalIsStrong() {
        for (rssi in listOf(null, 127, 0, -128, -76, -84, -85, -110)) {
            val policy = CodedPolicy(rssi)
            assertEquals(8, policy.coding)
            assertFalse(policy.high)
        }
        assertEquals(CodingReason.START, CodedPolicy(null).reason)
        assertEquals(CodingReason.WEAK, CodedPolicy(-85).reason)
        assertEquals(2, CodedPolicy(-75).coding)
        assertEquals(CodingReason.STRONG, CodedPolicy(-60).reason)
    }

    @Test fun isolatedWeakReadingsAndBurstsCannotChangeCoding() {
        val policy = CodedPolicy(-65)
        fun poll(now: Long, rssi: Int?) = policy.update(now, rssi, TrafficSample())
        poll(0, null)
        poll(5_000, -86)
        poll(5_500, -90)
        poll(10_000, -84)
        poll(15_000, -85)
        assertEquals(2, policy.coding)
        poll(20_000, -85)
        assertEquals(8, policy.coding)
        assertEquals(CodingReason.WEAK, policy.reason)
        poll(25_000, -70)
        poll(30_000, -70)
        poll(35_000, null)
        for (now in 40_000L..50_000L step 5_000L) poll(now, -75)
        assertEquals(8, policy.coding)
        poll(55_000, -75)
        assertEquals(2, policy.coding)
        assertEquals(CodingReason.STRONG, policy.reason)
        assertFalse(policy.high)
    }

    @Test fun blockedWriteFallsBackAndMissingRssiNeedsContinuousNewTrafficForRecovery() {
        val policy = CodedPolicy(-65)
        fun poll(now: Long, bytes: Long, write: Long = 0) =
            policy.update(now, null, TrafficSample(sent = bytes, writeMs = write))
        poll(0, 0)
        poll(5_000, 3_000)
        assertTrue(policy.high)
        poll(10_000, 3_000, 5_000)
        assertEquals(2, policy.coding)
        poll(15_000, 3_000, 10_000)
        assertEquals(8, policy.coding)
        assertEquals(CodingReason.STALL, policy.reason)
        assertFalse(policy.high)
        poll(20_000, 20_000)
        for (now in 25_000L..55_000L step 5_000L) poll(now, 20_000)
        assertEquals(8, policy.coding)
        for (now in 60_000L..80_000L step 5_000L) poll(now, now)
        assertEquals(8, policy.coding)
        poll(85_000, 85_000)
        assertEquals(2, policy.coding)
        assertEquals(CodingReason.RECOVERY, policy.reason)
        assertTrue(policy.high)
        poll(90_000, 85_000)
        assertTrue(policy.high)
        poll(95_000, 85_000)
        assertFalse(policy.high)
    }

    @Test fun oneWayStreamsAndLowDemandDoNotImplyFailure() {
        for (upload in listOf(true, false)) {
            val policy = CodedPolicy(-65)
            for (now in 0L..60_000L step 5_000L) {
                val bytes = if (now < 50_000) now / 100 else now
                policy.update(now, null, TrafficSample(
                    sent = if (upload) bytes else 0, received = if (upload) 0 else bytes,
                    peerAgeMs = if (upload) now else 0, pings = (now / 10_000).toInt()))
                assertEquals(2, policy.coding)
                assertEquals(now >= 50_000, policy.high)
            }
        }
    }

    @Test fun intermittentSignalCanRecoverUnderLoadUnlessFreshReadingsDisagree() {
        for (signal in listOf(-68, -80, -93)) {
            val policy = CodedPolicy(null)
            for (now in 0L..40_000L step 5_000L) {
                val rssi = signal.takeIf { now % 10_000L == 0L }
                policy.update(now, rssi, TrafficSample(received = now))
            }
            assertEquals(if (signal == -68) 2 else 8, policy.coding)
        }
    }

    @Test fun onlyNewUnansweredHeartbeatsAfterRecentActivityAreAStall() {
        fun sample(active: Boolean, replied: Boolean): CodedPolicy {
            val policy = CodedPolicy(-65)
            for (now in 0L..30_000L step 5_000L) {
                policy.update(now, null, TrafficSample(
                    sent = if (active && now > 0) 11_000 else 10_000, peerAgeMs = now,
                    dataAgeMs = now, pings = 15 + (now / 10_000 - 1).coerceAtLeast(0).toInt(),
                    pongs = if (replied && now >= 25_000) 15 else 14))
            }
            return policy
        }
        assertEquals(2, sample(false, false).coding)
        assertEquals(2, sample(true, true).coding)
        val stalled = sample(true, false)
        assertEquals(8, stalled.coding)
        assertEquals(CodingReason.STALL, stalled.reason)
    }

    @Test fun sleepAndResetDiscardOldActivityAndBreakDwellIntervals() {
        val policy = CodedPolicy(-65)
        policy.update(0, null, TrafficSample())
        policy.update(5_000, -86, TrafficSample(received = 10_000))
        assertTrue(policy.high)
        policy.update(95_000, -86, TrafficSample(received = 1_000_000, writeMs = 80_000))
        assertFalse(policy.high)
        assertEquals(2, policy.coding)
        policy.update(100_000, -86, TrafficSample())
        assertEquals(2, policy.coding)
        policy.update(105_000, -86, TrafficSample())
        assertEquals(8, policy.coding)
        policy.update(110_000, -70, TrafficSample())
        policy.update(180_000, -70, TrafficSample())
        assertEquals(8, policy.coding)
    }
}
