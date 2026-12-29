package io.github.carotinoid.wgni

import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class TuningSettingsTest {
    private val prefs = RuntimeEnvironment.getApplication().getSharedPreferences("choices", 0)

    @Test fun defaultsMatchExistingHardcodedConstants() {
        val a = ProviderTuning.DEFAULT
        assertTrue(a.allowPeerTuning)
        assertEquals(CodedAdvInterval.LOW, a.codedAdvertiseInterval)
        assertEquals(CodedTxPower.HIGH, a.codedTxPower)
        assertEquals(8, a.autoClassicBeaconDelaySec)
        assertEquals(120, a.providerSetupTimeoutSec)
        assertTrue(a.isDefault())

        val b = ReceiverTuning.DEFAULT
        assertEquals(1500, b.vpnMtu)
        assertTrue(b.dnsCacheEnabled)
        assertEquals(512, b.dnsCacheMaxEntries)
        assertEquals(300, b.dnsCacheMaxTtlSec)
        assertEquals(8, b.dnsSlowAlertSec)
        assertTrue(b.codedTunRetryEnabled)
        assertEquals(24, b.codedTunRetryBudgetMs)
        assertEquals(120, b.receiverSetupTimeoutSec)
        assertEquals(8, b.autoSwitchHeadStartSec)
        assertFalse(b.blockQuic)
        assertTrue(b.vpnAllowedApps.isEmpty())
        assertTrue(b.isDefault())

        val s = SyncTuning.DEFAULT
        assertEquals(20, s.heartbeatIdleSec)
        assertEquals(10, s.heartbeatResponseSec)
        assertEquals(15, s.codedHeartbeatResponseSec)
        assertEquals(3, s.heartbeatMaxMisses)
        assertEquals(4, s.codedHeartbeatMaxMisses)
        assertEquals(90, s.recoveryWindowSec)
        assertEquals(5, s.writeStallSec)
        assertEquals(10, s.codedWriteStallSec)
        assertEquals(8, s.codedPhy)
        assertEquals(TcpSplitMode.ADAPTIVE, s.codedTcpSplitMode)
        assertEquals(1500, s.codedTcpMaxBytes)
        assertEquals(768, s.codedTcpMinBytes)
        assertEquals(32, s.codedTcpTrimBytes)
        assertEquals(32, s.codedQueueMaxPackets)
        assertTrue(s.codedQueueAdaptive)
        assertEquals(32, s.codedQueueMaxKb)
        assertEquals(4, s.codedQueueMinKb)
        assertTrue(s.codedAckPriority)
        assertEquals(4, s.codedAckGroupMax)
        assertEquals(3942, s.classicBatchBytes)
        assertEquals(15, s.classicCoalesceTenthsMs)
        assertEquals(8, s.classicAckGroupMax)
        assertEquals(16384, s.btMaxRecordBytes)
        assertTrue(s.awareTcpNoDelay)
        assertEquals(0, s.nonCodedDownloadSplitBytes)
        assertEquals(1500, s.syncedVpnMtu)
        assertTrue(s.isDefault())
    }

    @Test fun preferencesSaveLoadAndResetIndependently() {
        prefs.edit().clear().apply()
        val a = ProviderTuning(
            allowPeerTuning = false,
            codedAdvertiseInterval = CodedAdvInterval.HIGH,
            codedTxPower = CodedTxPower.LOW,
            autoClassicBeaconDelaySec = 0,
            providerSetupTimeoutSec = 60
        )
        val b = ReceiverTuning(
            vpnMtu = 1280,
            dnsCacheEnabled = false,
            dnsCacheMaxEntries = 128,
            dnsCacheMaxTtlSec = 60,
            dnsSlowAlertSec = 5,
            codedTunRetryEnabled = false,
            codedTunRetryBudgetMs = 40,
            receiverSetupTimeoutSec = 90,
            autoSwitchHeadStartSec = 3,
            blockQuic = true,
            vpnAllowedApps = setOf(" com.example.browser ", "", "com.example.chat", "com.example.browser")
        )
        val s = SyncTuning(
            heartbeatIdleSec = 15,
            heartbeatResponseSec = 7,
            codedHeartbeatResponseSec = 20,
            heartbeatMaxMisses = 2,
            codedHeartbeatMaxMisses = 5,
            recoveryWindowSec = 120,
            writeStallSec = 4,
            codedWriteStallSec = 12,
            codedPhy = 2,
            codedTcpSplitMode = TcpSplitMode.FIXED,
            codedTcpMaxBytes = 1200,
            codedTcpMinBytes = 600,
            codedTcpTrimBytes = 0,
            codedQueueMaxPackets = 16,
            codedQueueAdaptive = false,
            codedQueueMaxKb = 16,
            codedQueueMinKb = 8,
            codedAckPriority = false,
            codedAckGroupMax = 2,
            classicBatchBytes = 2048,
            classicCoalesceTenthsMs = 0,
            classicAckGroupMax = 4,
            btMaxRecordBytes = 4096,
            awareTcpNoDelay = false,
            nonCodedDownloadSplitBytes = 1024
        )
        a.save(prefs)
        b.save(prefs)
        s.save(prefs)
        assertEquals(a, ProviderTuning.load(prefs))
        val expectedB = b.copy(vpnAllowedApps = sortedSetOf("com.example.browser", "com.example.chat"))
        assertEquals(expectedB, ReceiverTuning.load(prefs))
        assertEquals(s, SyncTuning.load(prefs))

        ProviderTuning.reset(prefs)
        assertEquals(ProviderTuning.DEFAULT, ProviderTuning.load(prefs))
        assertEquals(expectedB, ReceiverTuning.load(prefs))
        assertEquals(s, SyncTuning.load(prefs))

        // Saving an empty allowlist removes the stored preference cleanly.
        expectedB.copy(vpnAllowedApps = emptySet()).save(prefs)
        assertFalse(prefs.contains("tune_b_vpn_allowed_apps"))
        assertTrue(ReceiverTuning.load(prefs).vpnAllowedApps.isEmpty())

        // Restore allowlist and verify reset clears both new fields.
        expectedB.save(prefs)
        ReceiverTuning.reset(prefs)
        SyncTuning.reset(prefs)
        assertEquals(ReceiverTuning.DEFAULT, ReceiverTuning.load(prefs))
        assertEquals(SyncTuning.DEFAULT, SyncTuning.load(prefs))
    }

    @Test fun sanitizeClampsBoundsAndCoupledLimits() {
        val raw = SyncTuning(
            heartbeatIdleSec = 1,
            heartbeatResponseSec = 999,
            codedPhy = 99,
            codedTcpMaxBytes = 900,
            codedTcpMinBytes = 1400,
            codedTcpTrimBytes = -5,
            codedQueueMaxPackets = 999,
            codedQueueMaxKb = 8,
            codedQueueMinKb = 64,
            classicBatchBytes = 100,
            classicCoalesceTenthsMs = 500,
            btMaxRecordBytes = 99999,
            nonCodedDownloadSplitBytes = 200,
            syncedVpnMtu = 300
        ).sanitized()
        assertEquals(5, raw.heartbeatIdleSec)
        assertEquals(60, raw.heartbeatResponseSec)
        assertEquals(8, raw.codedPhy)
        assertEquals(900, raw.codedTcpMaxBytes)
        assertEquals(900, raw.codedTcpMinBytes)
        assertEquals(0, raw.codedTcpTrimBytes)
        assertEquals(128, raw.codedQueueMaxPackets)
        assertEquals(8, raw.codedQueueMaxKb)
        assertEquals(8, raw.codedQueueMinKb)
        assertEquals(512, raw.classicBatchBytes)
        assertEquals(200, raw.classicCoalesceTenthsMs)
        assertEquals(16384, raw.btMaxRecordBytes)
        assertEquals(0, raw.nonCodedDownloadSplitBytes)
        assertEquals(576, raw.syncedVpnMtu)

        assertEquals(576, raw.effectiveCodedTcpMax())
        assertEquals(576, raw.effectiveCodedTcpMin())
        assertEquals(576, raw.effectiveNonCodedSplitMax())
    }

    @Test fun wireCodecRoundTripsValidatesVersionLengthAndClamps() {
        val custom = SyncTuning(
            heartbeatIdleSec = 30,
            heartbeatResponseSec = 12,
            codedHeartbeatResponseSec = 25,
            heartbeatMaxMisses = 5,
            codedHeartbeatMaxMisses = 6,
            recoveryWindowSec = 180,
            writeStallSec = 8,
            codedWriteStallSec = 15,
            codedPhy = 2,
            codedTcpSplitMode = TcpSplitMode.FIXED,
            codedTcpMaxBytes = 1200,
            codedTcpMinBytes = 640,
            codedTcpTrimBytes = 16,
            codedQueueMaxPackets = 24,
            codedQueueAdaptive = false,
            codedQueueMaxKb = 24,
            codedQueueMinKb = 6,
            codedAckPriority = false,
            codedAckGroupMax = 2,
            classicBatchBytes = 2000,
            classicCoalesceTenthsMs = 5,
            classicAckGroupMax = 3,
            btMaxRecordBytes = 4096,
            awareTcpNoDelay = false,
            nonCodedDownloadSplitBytes = 1100,
            syncedVpnMtu = 1280
        )
        val encoded = custom.encode()
        assertEquals(SyncTuning.WIRE_SIZE, encoded.size)
        assertEquals(custom, SyncTuning.decode(encoded))

        val badVersion = encoded.copyOf().apply { this[0] = 2 }
        assertNull(SyncTuning.decode(badVersion))
        assertNull(SyncTuning.decode(encoded.copyOf(encoded.size - 1)))
        assertNull(SyncTuning.decode(encoded + byteArrayOf(0)))
        assertNull(SyncTuning.decode(ByteArray(0)))

        // Crafted out-of-range payload is safely clamped.
        val crafted = encoded.copyOf().apply {
            this[2] = 0 // idle -> 5
            this[11] = 7 // codedPhy -> 8
        }
        val decoded = requireNotNull(SyncTuning.decode(crafted))
        assertEquals(5, decoded.heartbeatIdleSec)
        assertEquals(8, decoded.codedPhy)
    }
}
