package io.github.carotinoid.wgni

import org.junit.Assert.*
import org.junit.Test

class TuningPresetsTest {

    @Test fun defaultsMatchDefaultPresetInEveryTransport() {
        val d = SyncTuning.DEFAULT
        assertEquals(TuningPresets.AWARE_DEFAULT, TuningPresets.match(PresetTransport.AWARE, d))
        assertEquals(TuningPresets.CLASSIC_DEFAULT, TuningPresets.match(PresetTransport.CLASSIC, d))
        assertEquals(TuningPresets.CODED_DEFAULT, TuningPresets.match(PresetTransport.CODED, d))
        assertEquals(0, TuningPresets.nonDefaultTransportCount(d))
    }

    @Test fun everyPresetMatchesOnlyItselfAndRoundTripsOverWire() {
        for (preset in TuningPresets.ALL) {
            val applied = preset.applyTo(SyncTuning.DEFAULT)
            assertEquals(preset, TuningPresets.match(preset.transport, applied))
            val peerMatches = TuningPresets.forTransport(preset.transport).filter { it.matches(applied) }
            assertEquals(listOf(preset), peerMatches)

            val wire = applied.encode()
            assertEquals(SyncTuning.WIRE_SIZE, wire.size)
            assertEquals(applied, SyncTuning.decode(wire))
        }
    }

    @Test fun applyingCodedPresetPreservesClassicAndAwareSettings() {
        val withClassic = TuningPresets.CLASSIC_HIGH_THROUGHPUT.applyTo(SyncTuning.DEFAULT)
        val withBoth = TuningPresets.CODED_EXTREME_RANGE.applyTo(withClassic)

        assertEquals(12288, withBoth.classicBatchBytes)
        assertEquals(0, withBoth.classicCoalesceTenthsMs)
        assertEquals(9, withBoth.classicAckGroupMax)
        assertEquals(8, withBoth.codedPhy)
        assertEquals(TcpSplitMode.ADAPTIVE, withBoth.codedTcpSplitMode)
        assertEquals(768, withBoth.codedTcpMaxBytes)
        assertEquals(512, withBoth.codedTcpMinBytes)
        assertTrue(withBoth.codedQueueAdaptive)
        assertEquals(12, withBoth.codedQueueMaxKb)
        assertEquals(9, withBoth.codedAckGroupMax)
        // Unrelated heartbeat and record limits remain untouched.
        assertEquals(SyncTuning.DEFAULT.heartbeatIdleSec, withBoth.heartbeatIdleSec)
        assertEquals(SyncTuning.DEFAULT.btMaxRecordBytes, withBoth.btMaxRecordBytes)

        assertEquals(TuningPresets.CLASSIC_HIGH_THROUGHPUT, TuningPresets.match(PresetTransport.CLASSIC, withBoth))
        assertEquals(TuningPresets.CODED_EXTREME_RANGE, TuningPresets.match(PresetTransport.CODED, withBoth))
        assertEquals(TuningPresets.AWARE_DEFAULT, TuningPresets.match(PresetTransport.AWARE, withBoth))
        assertEquals(2, TuningPresets.nonDefaultTransportCount(withBoth))
    }

    @Test fun switchingCodedPresetsResetsPreviousCodedOverrides() {
        val extreme = TuningPresets.CODED_EXTREME_RANGE.applyTo(SyncTuning.DEFAULT)
        val fastS2 = TuningPresets.CODED_FAST_S2.applyTo(extreme)

        assertEquals(2, fastS2.codedPhy)
        assertEquals(1500, fastS2.codedTcpMaxBytes)
        assertEquals(768, fastS2.codedTcpMinBytes)
        assertEquals(32, fastS2.codedQueueMaxKb)
        assertEquals(4, fastS2.codedAckGroupMax)
        assertEquals(TuningPresets.CODED_FAST_S2, TuningPresets.match(PresetTransport.CODED, fastS2))
    }

    @Test fun manualEditFallsBackToCustomForAffectedTransportOnly() {
        val customClassic = SyncTuning.DEFAULT.copy(classicBatchBytes = 6144)
        assertNull(TuningPresets.match(PresetTransport.CLASSIC, customClassic))
        assertEquals(TuningPresets.AWARE_DEFAULT, TuningPresets.match(PresetTransport.AWARE, customClassic))
        assertEquals(TuningPresets.CODED_DEFAULT, TuningPresets.match(PresetTransport.CODED, customClassic))
        assertEquals(1, TuningPresets.nonDefaultTransportCount(customClassic))
    }

    @Test fun verifiedSimulatorValuesMatchExpectedPresets() {
        val awareBulk = TuningPresets.AWARE_BULK.applyTo(SyncTuning.DEFAULT)
        assertFalse(awareBulk.awareTcpNoDelay)
        assertEquals(0, awareBulk.nonCodedDownloadSplitBytes)

        val awareEdge = TuningPresets.AWARE_WALL_EDGE.applyTo(SyncTuning.DEFAULT)
        assertTrue(awareEdge.awareTcpNoDelay)
        assertEquals(768, awareEdge.nonCodedDownloadSplitBytes)

        val classicLowLat = TuningPresets.CLASSIC_LOW_LATENCY.applyTo(SyncTuning.DEFAULT)
        assertEquals(8192, classicLowLat.classicBatchBytes)
        assertEquals(0, classicLowLat.classicCoalesceTenthsMs)
        assertEquals(4, classicLowLat.classicAckGroupMax)
        assertEquals(0, classicLowLat.nonCodedDownloadSplitBytes)

        val classicEdge = TuningPresets.CLASSIC_WALL_EDGE.applyTo(SyncTuning.DEFAULT)
        assertEquals(3942, classicEdge.classicBatchBytes)
        assertEquals(15, classicEdge.classicCoalesceTenthsMs)
        assertEquals(8, classicEdge.classicAckGroupMax)
        assertEquals(768, classicEdge.nonCodedDownloadSplitBytes)

        val codedWalls = TuningPresets.CODED_HEAVY_WALLS.applyTo(SyncTuning.DEFAULT)
        assertEquals(8, codedWalls.codedPhy)
        assertEquals(1500, codedWalls.codedTcpMaxBytes)
        assertEquals(512, codedWalls.codedTcpMinBytes)
        assertEquals(16, codedWalls.codedQueueMaxKb)
        assertEquals(9, codedWalls.codedAckGroupMax)
    }
}
