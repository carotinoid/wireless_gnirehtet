package io.github.carotinoid.wgni

import android.bluetooth.le.AdvertisingSetParameters
import android.content.SharedPreferences
import java.nio.ByteBuffer

internal enum class CodedAdvInterval(val wireCode: Int, val androidValue: Int) {
    LOW(0, AdvertisingSetParameters.INTERVAL_LOW),
    MEDIUM(1, AdvertisingSetParameters.INTERVAL_MEDIUM),
    HIGH(2, AdvertisingSetParameters.INTERVAL_HIGH);

    companion object {
        fun fromName(name: String?) = entries.firstOrNull { it.name == name } ?: LOW
    }
}

internal enum class CodedTxPower(val wireCode: Int, val androidValue: Int) {
    HIGH(0, AdvertisingSetParameters.TX_POWER_HIGH),
    MEDIUM(1, AdvertisingSetParameters.TX_POWER_MEDIUM),
    LOW(2, AdvertisingSetParameters.TX_POWER_LOW);

    companion object {
        fun fromName(name: String?) = entries.firstOrNull { it.name == name } ?: HIGH
    }
}

internal enum class TcpSplitMode(val wireCode: Int) {
    ADAPTIVE(0),
    FIXED(1),
    OFF(2);

    companion object {
        fun fromName(name: String?) = entries.firstOrNull { it.name == name } ?: ADAPTIVE
        fun fromWire(code: Int) = entries.firstOrNull { it.wireCode == code } ?: ADAPTIVE
    }
}

// Provider-only (A) settings that cannot be pushed by B because they govern
// pre-connection discovery/advertising or local consent policy.
internal data class ProviderTuning(
    val allowPeerTuning: Boolean = true,
    val codedAdvertiseInterval: CodedAdvInterval = CodedAdvInterval.LOW,
    val codedTxPower: CodedTxPower = CodedTxPower.HIGH,
    val autoClassicBeaconDelaySec: Int = 8,
    val providerSetupTimeoutSec: Int = 120
) {
    fun sanitized() = copy(
        autoClassicBeaconDelaySec = autoClassicBeaconDelaySec.coerceIn(0, 30),
        providerSetupTimeoutSec = providerSetupTimeoutSec.coerceIn(30, 300)
    )

    fun isDefault() = sanitized() == DEFAULT

    fun save(prefs: SharedPreferences) {
        val clean = sanitized()
        prefs.edit()
            .putBoolean(KEY_ALLOW_PEER, clean.allowPeerTuning)
            .putString(KEY_ADV_INTERVAL, clean.codedAdvertiseInterval.name)
            .putString(KEY_TX_POWER, clean.codedTxPower.name)
            .putInt(KEY_CLASSIC_DELAY, clean.autoClassicBeaconDelaySec)
            .putInt(KEY_SETUP_TIMEOUT, clean.providerSetupTimeoutSec)
            .apply()
    }

    companion object {
        val DEFAULT = ProviderTuning()
        private const val KEY_ALLOW_PEER = "tune_a_allow_peer_tuning"
        private const val KEY_ADV_INTERVAL = "tune_a_coded_adv_interval"
        private const val KEY_TX_POWER = "tune_a_coded_tx_power"
        private const val KEY_CLASSIC_DELAY = "tune_a_auto_classic_delay_sec"
        private const val KEY_SETUP_TIMEOUT = "tune_a_setup_timeout_sec"

        fun load(prefs: SharedPreferences) = ProviderTuning(
            allowPeerTuning = prefs.getBoolean(KEY_ALLOW_PEER, DEFAULT.allowPeerTuning),
            codedAdvertiseInterval = CodedAdvInterval.fromName(prefs.getString(KEY_ADV_INTERVAL, null)),
            codedTxPower = CodedTxPower.fromName(prefs.getString(KEY_TX_POWER, null)),
            autoClassicBeaconDelaySec = prefs.getInt(KEY_CLASSIC_DELAY, DEFAULT.autoClassicBeaconDelaySec),
            providerSetupTimeoutSec = prefs.getInt(KEY_SETUP_TIMEOUT, DEFAULT.providerSetupTimeoutSec)
        ).sanitized()

        fun reset(prefs: SharedPreferences) {
            prefs.edit()
                .remove(KEY_ALLOW_PEER)
                .remove(KEY_ADV_INTERVAL)
                .remove(KEY_TX_POWER)
                .remove(KEY_CLASSIC_DELAY)
                .remove(KEY_SETUP_TIMEOUT)
                .apply()
        }
    }
}

// Receiver-only (B) settings applied locally on B. vpnMtu is additionally
// coupled into SyncTuning on the wire so A can keep downstream segments within B's MTU.
internal data class ReceiverTuning(
    val vpnMtu: Int = 1500,
    val dnsCacheEnabled: Boolean = true,
    val dnsCacheMaxEntries: Int = 512,
    val dnsCacheMaxTtlSec: Int = 300,
    val dnsSlowAlertSec: Int = 8,
    val codedTunRetryEnabled: Boolean = true,
    val codedTunRetryBudgetMs: Int = 24,
    val receiverSetupTimeoutSec: Int = 120,
    val autoSwitchHeadStartSec: Int = 8,
    val blockQuic: Boolean = false,
    val vpnAllowedApps: Set<String> = emptySet()
) {
    fun sanitized() = copy(
        vpnMtu = vpnMtu.coerceIn(576, 1500),
        dnsCacheMaxEntries = dnsCacheMaxEntries.coerceIn(32, 2048),
        dnsCacheMaxTtlSec = dnsCacheMaxTtlSec.coerceIn(30, 1800),
        dnsSlowAlertSec = dnsSlowAlertSec.coerceIn(2, 30),
        codedTunRetryBudgetMs = codedTunRetryBudgetMs.coerceIn(5, 100),
        receiverSetupTimeoutSec = receiverSetupTimeoutSec.coerceIn(30, 300),
        autoSwitchHeadStartSec = autoSwitchHeadStartSec.coerceIn(0, 30),
        vpnAllowedApps = vpnAllowedApps.asSequence().map { it.trim() }.filter { it.isNotEmpty() }.toSortedSet()
    )

    fun isDefault() = sanitized() == DEFAULT

    fun save(prefs: SharedPreferences) {
        val clean = sanitized()
        val editor = prefs.edit()
            .putInt(KEY_VPN_MTU, clean.vpnMtu)
            .putBoolean(KEY_DNS_CACHE, clean.dnsCacheEnabled)
            .putInt(KEY_DNS_CACHE_ENTRIES, clean.dnsCacheMaxEntries)
            .putInt(KEY_DNS_CACHE_TTL, clean.dnsCacheMaxTtlSec)
            .putInt(KEY_DNS_SLOW, clean.dnsSlowAlertSec)
            .putBoolean(KEY_TUN_RETRY, clean.codedTunRetryEnabled)
            .putInt(KEY_TUN_RETRY_BUDGET, clean.codedTunRetryBudgetMs)
            .putInt(KEY_SETUP_TIMEOUT, clean.receiverSetupTimeoutSec)
            .putInt(KEY_AUTO_SWITCH_HEAD_START, clean.autoSwitchHeadStartSec)
            .putBoolean(KEY_BLOCK_QUIC, clean.blockQuic)
        if (clean.vpnAllowedApps.isEmpty()) editor.remove(KEY_VPN_ALLOWED_APPS)
        else editor.putStringSet(KEY_VPN_ALLOWED_APPS, LinkedHashSet(clean.vpnAllowedApps))
        editor.apply()
    }

    companion object {
        val DEFAULT = ReceiverTuning()
        private const val KEY_VPN_MTU = "tune_b_vpn_mtu"
        private const val KEY_DNS_CACHE = "tune_b_dns_cache_enabled"
        private const val KEY_DNS_CACHE_ENTRIES = "tune_b_dns_cache_max_entries"
        private const val KEY_DNS_CACHE_TTL = "tune_b_dns_cache_max_ttl_sec"
        private const val KEY_DNS_SLOW = "tune_b_dns_slow_alert_sec"
        private const val KEY_TUN_RETRY = "tune_b_coded_tun_retry_enabled"
        private const val KEY_TUN_RETRY_BUDGET = "tune_b_coded_tun_retry_budget_ms"
        private const val KEY_SETUP_TIMEOUT = "tune_b_setup_timeout_sec"
        private const val KEY_AUTO_SWITCH_HEAD_START = "tune_b_auto_switch_head_start_sec"
        private const val KEY_BLOCK_QUIC = "tune_b_block_quic"
        private const val KEY_VPN_ALLOWED_APPS = "tune_b_vpn_allowed_apps"

        fun load(prefs: SharedPreferences) = ReceiverTuning(
            vpnMtu = prefs.getInt(KEY_VPN_MTU, DEFAULT.vpnMtu),
            dnsCacheEnabled = prefs.getBoolean(KEY_DNS_CACHE, DEFAULT.dnsCacheEnabled),
            dnsCacheMaxEntries = prefs.getInt(KEY_DNS_CACHE_ENTRIES, DEFAULT.dnsCacheMaxEntries),
            dnsCacheMaxTtlSec = prefs.getInt(KEY_DNS_CACHE_TTL, DEFAULT.dnsCacheMaxTtlSec),
            dnsSlowAlertSec = prefs.getInt(KEY_DNS_SLOW, DEFAULT.dnsSlowAlertSec),
            codedTunRetryEnabled = prefs.getBoolean(KEY_TUN_RETRY, DEFAULT.codedTunRetryEnabled),
            codedTunRetryBudgetMs = prefs.getInt(KEY_TUN_RETRY_BUDGET, DEFAULT.codedTunRetryBudgetMs),
            receiverSetupTimeoutSec = prefs.getInt(KEY_SETUP_TIMEOUT, DEFAULT.receiverSetupTimeoutSec),
            autoSwitchHeadStartSec = prefs.getInt(KEY_AUTO_SWITCH_HEAD_START, DEFAULT.autoSwitchHeadStartSec),
            blockQuic = prefs.getBoolean(KEY_BLOCK_QUIC, DEFAULT.blockQuic),
            vpnAllowedApps = prefs.getStringSet(KEY_VPN_ALLOWED_APPS, null)?.toSet().orEmpty()
        ).sanitized()

        fun reset(prefs: SharedPreferences) {
            prefs.edit()
                .remove(KEY_VPN_MTU)
                .remove(KEY_DNS_CACHE)
                .remove(KEY_DNS_CACHE_ENTRIES)
                .remove(KEY_DNS_CACHE_TTL)
                .remove(KEY_DNS_SLOW)
                .remove(KEY_TUN_RETRY)
                .remove(KEY_TUN_RETRY_BUDGET)
                .remove(KEY_SETUP_TIMEOUT)
                .remove(KEY_AUTO_SWITCH_HEAD_START)
                .remove(KEY_BLOCK_QUIC)
                .remove(KEY_VPN_ALLOWED_APPS)
                .apply()
        }
    }
}

// Edited under <B · Receiver> and automatically synced to A during handshake
// when both peers support tuning sync and A allows peer tuning.
internal data class SyncTuning(
    val heartbeatIdleSec: Int = 20,
    val heartbeatResponseSec: Int = 10,
    val codedHeartbeatResponseSec: Int = 15,
    val heartbeatMaxMisses: Int = 3,
    val codedHeartbeatMaxMisses: Int = 4,
    val recoveryWindowSec: Int = 90,
    val writeStallSec: Int = 5,
    val codedWriteStallSec: Int = 10,
    val codedPhy: Int = 8,
    val codedTcpSplitMode: TcpSplitMode = TcpSplitMode.ADAPTIVE,
    val codedTcpMaxBytes: Int = 1500,
    val codedTcpMinBytes: Int = 768,
    val codedTcpTrimBytes: Int = 32,
    val codedQueueMaxPackets: Int = 32,
    val codedQueueAdaptive: Boolean = true,
    val codedQueueMaxKb: Int = 32,
    val codedQueueMinKb: Int = 4,
    val codedAckPriority: Boolean = true,
    val codedAckGroupMax: Int = 4,
    val classicBatchBytes: Int = 3942,
    val classicCoalesceTenthsMs: Int = 15,
    val classicAckGroupMax: Int = 8,
    val btMaxRecordBytes: Int = 16384,
    val awareTcpNoDelay: Boolean = true,
    val nonCodedDownloadSplitBytes: Int = 0,
    // Wire-coupled from ReceiverTuning.vpnMtu; not persisted under tune_s_*.
    val syncedVpnMtu: Int = 1500
) {
    fun sanitized(): SyncTuning {
        val maxTcp = codedTcpMaxBytes.coerceIn(512, 1500)
        val minTcp = codedTcpMinBytes.coerceIn(512, maxTcp)
        val maxKb = codedQueueMaxKb.coerceIn(4, 128)
        val minKb = codedQueueMinKb.coerceIn(2, minOf(64, maxKb))
        val nonCoded = if (nonCodedDownloadSplitBytes < 512) 0 else nonCodedDownloadSplitBytes.coerceAtMost(1500)
        return copy(
            heartbeatIdleSec = heartbeatIdleSec.coerceIn(5, 120),
            heartbeatResponseSec = heartbeatResponseSec.coerceIn(3, 60),
            codedHeartbeatResponseSec = codedHeartbeatResponseSec.coerceIn(5, 60),
            heartbeatMaxMisses = heartbeatMaxMisses.coerceIn(1, 10),
            codedHeartbeatMaxMisses = codedHeartbeatMaxMisses.coerceIn(1, 10),
            recoveryWindowSec = recoveryWindowSec.coerceIn(30, 300),
            writeStallSec = writeStallSec.coerceIn(2, 30),
            codedWriteStallSec = codedWriteStallSec.coerceIn(3, 60),
            codedPhy = if (codedPhy == 2) 2 else 8,
            codedTcpMaxBytes = maxTcp,
            codedTcpMinBytes = minTcp,
            codedTcpTrimBytes = codedTcpTrimBytes.coerceIn(0, 64),
            codedQueueMaxPackets = codedQueueMaxPackets.coerceIn(4, 128),
            codedQueueMaxKb = maxKb,
            codedQueueMinKb = minKb,
            codedAckGroupMax = codedAckGroupMax.coerceIn(1, 16),
            classicBatchBytes = classicBatchBytes.coerceIn(512, 16384),
            classicCoalesceTenthsMs = classicCoalesceTenthsMs.coerceIn(0, 200),
            classicAckGroupMax = classicAckGroupMax.coerceIn(1, 16),
            btMaxRecordBytes = btMaxRecordBytes.coerceIn(512, 16384),
            nonCodedDownloadSplitBytes = nonCoded,
            syncedVpnMtu = syncedVpnMtu.coerceIn(576, 1500)
        )
    }

    fun isDefault() = sanitized().copy(syncedVpnMtu = 1500) == DEFAULT

    fun withVpnMtu(mtu: Int) = copy(syncedVpnMtu = mtu).sanitized()

    fun effectiveCodedTcpMax(): Int = minOf(codedTcpMaxBytes, syncedVpnMtu).coerceIn(512, 1500)

    fun effectiveCodedTcpMin(): Int = minOf(codedTcpMinBytes, effectiveCodedTcpMax()).coerceIn(512, 1500)

    fun effectiveNonCodedSplitMax(): Int {
        val manual = if (nonCodedDownloadSplitBytes < 512) 0 else nonCodedDownloadSplitBytes.coerceAtMost(1500)
        val mtuCap = if (syncedVpnMtu < 1500) syncedVpnMtu.coerceIn(576, 1500) else 0
        return when {
            manual > 0 && mtuCap > 0 -> minOf(manual, mtuCap)
            manual > 0 -> manual
            mtuCap > 0 -> mtuCap
            else -> 0
        }
    }

    fun encode(): ByteArray {
        val s = sanitized()
        val flags = (if (s.codedQueueAdaptive) FLAG_QUEUE_ADAPTIVE else 0) or
            (if (s.codedAckPriority) FLAG_ACK_PRIORITY else 0) or
            (if (s.awareTcpNoDelay) FLAG_AWARE_NODELAY else 0)
        val buf = ByteBuffer.allocate(WIRE_SIZE)
        buf.put(WIRE_VERSION.toByte())
        buf.put(flags.toByte())
        buf.put(s.heartbeatIdleSec.toByte())
        buf.put(s.heartbeatResponseSec.toByte())
        buf.put(s.codedHeartbeatResponseSec.toByte())
        buf.put(s.heartbeatMaxMisses.toByte())
        buf.put(s.codedHeartbeatMaxMisses.toByte())
        buf.putShort(s.recoveryWindowSec.toShort())
        buf.put(s.writeStallSec.toByte())
        buf.put(s.codedWriteStallSec.toByte())
        buf.put(s.codedPhy.toByte())
        buf.put(s.codedTcpSplitMode.wireCode.toByte())
        buf.putShort(s.codedTcpMaxBytes.toShort())
        buf.putShort(s.codedTcpMinBytes.toShort())
        buf.put(s.codedTcpTrimBytes.toByte())
        buf.put(s.codedQueueMaxPackets.toByte())
        buf.put(s.codedQueueMaxKb.toByte())
        buf.put(s.codedQueueMinKb.toByte())
        buf.put(s.codedAckGroupMax.toByte())
        buf.putShort(s.classicBatchBytes.toShort())
        buf.put(s.classicCoalesceTenthsMs.toByte())
        buf.put(s.classicAckGroupMax.toByte())
        buf.putShort(s.btMaxRecordBytes.toShort())
        buf.putShort(s.nonCodedDownloadSplitBytes.toShort())
        buf.putShort(s.syncedVpnMtu.toShort())
        return buf.array().copyOf(buf.position())
    }

    fun save(prefs: SharedPreferences) {
        val s = sanitized()
        prefs.edit()
            .putInt(KEY_HB_IDLE, s.heartbeatIdleSec)
            .putInt(KEY_HB_RESP, s.heartbeatResponseSec)
            .putInt(KEY_CODED_HB_RESP, s.codedHeartbeatResponseSec)
            .putInt(KEY_HB_MISSES, s.heartbeatMaxMisses)
            .putInt(KEY_CODED_HB_MISSES, s.codedHeartbeatMaxMisses)
            .putInt(KEY_RECOVERY_WINDOW, s.recoveryWindowSec)
            .putInt(KEY_WRITE_STALL, s.writeStallSec)
            .putInt(KEY_CODED_WRITE_STALL, s.codedWriteStallSec)
            .putInt(KEY_CODED_PHY, s.codedPhy)
            .putString(KEY_CODED_SPLIT_MODE, s.codedTcpSplitMode.name)
            .putInt(KEY_CODED_TCP_MAX, s.codedTcpMaxBytes)
            .putInt(KEY_CODED_TCP_MIN, s.codedTcpMinBytes)
            .putInt(KEY_CODED_TCP_TRIM, s.codedTcpTrimBytes)
            .putInt(KEY_CODED_Q_PACKETS, s.codedQueueMaxPackets)
            .putBoolean(KEY_CODED_Q_ADAPTIVE, s.codedQueueAdaptive)
            .putInt(KEY_CODED_Q_MAX_KB, s.codedQueueMaxKb)
            .putInt(KEY_CODED_Q_MIN_KB, s.codedQueueMinKb)
            .putBoolean(KEY_CODED_ACK_PRIORITY, s.codedAckPriority)
            .putInt(KEY_CODED_ACK_GROUP, s.codedAckGroupMax)
            .putInt(KEY_CLASSIC_BATCH, s.classicBatchBytes)
            .putInt(KEY_CLASSIC_COALESCE, s.classicCoalesceTenthsMs)
            .putInt(KEY_CLASSIC_ACK_GROUP, s.classicAckGroupMax)
            .putInt(KEY_BT_MAX_RECORD, s.btMaxRecordBytes)
            .putBoolean(KEY_AWARE_NODELAY, s.awareTcpNoDelay)
            .putInt(KEY_NON_CODED_SPLIT, s.nonCodedDownloadSplitBytes)
            .apply()
    }

    companion object {
        val DEFAULT = SyncTuning()
        const val WIRE_VERSION = 1
        const val WIRE_SIZE = 32
        const val MAX_WIRE_BYTES = 128
        private const val FLAG_QUEUE_ADAPTIVE = 1
        private const val FLAG_ACK_PRIORITY = 2
        private const val FLAG_AWARE_NODELAY = 4

        private const val KEY_HB_IDLE = "tune_s_hb_idle_sec"
        private const val KEY_HB_RESP = "tune_s_hb_resp_sec"
        private const val KEY_CODED_HB_RESP = "tune_s_coded_hb_resp_sec"
        private const val KEY_HB_MISSES = "tune_s_hb_misses"
        private const val KEY_CODED_HB_MISSES = "tune_s_coded_hb_misses"
        private const val KEY_RECOVERY_WINDOW = "tune_s_recovery_window_sec"
        private const val KEY_WRITE_STALL = "tune_s_write_stall_sec"
        private const val KEY_CODED_WRITE_STALL = "tune_s_coded_write_stall_sec"
        private const val KEY_CODED_PHY = "tune_s_coded_phy"
        private const val KEY_CODED_SPLIT_MODE = "tune_s_coded_split_mode"
        private const val KEY_CODED_TCP_MAX = "tune_s_coded_tcp_max_bytes"
        private const val KEY_CODED_TCP_MIN = "tune_s_coded_tcp_min_bytes"
        private const val KEY_CODED_TCP_TRIM = "tune_s_coded_tcp_trim_bytes"
        private const val KEY_CODED_Q_PACKETS = "tune_s_coded_queue_max_packets"
        private const val KEY_CODED_Q_ADAPTIVE = "tune_s_coded_queue_adaptive"
        private const val KEY_CODED_Q_MAX_KB = "tune_s_coded_queue_max_kb"
        private const val KEY_CODED_Q_MIN_KB = "tune_s_coded_queue_min_kb"
        private const val KEY_CODED_ACK_PRIORITY = "tune_s_coded_ack_priority"
        private const val KEY_CODED_ACK_GROUP = "tune_s_coded_ack_group"
        private const val KEY_CLASSIC_BATCH = "tune_s_classic_batch_bytes"
        private const val KEY_CLASSIC_COALESCE = "tune_s_classic_coalesce_tenths_ms"
        private const val KEY_CLASSIC_ACK_GROUP = "tune_s_classic_ack_group"
        private const val KEY_BT_MAX_RECORD = "tune_s_bt_max_record_bytes"
        private const val KEY_AWARE_NODELAY = "tune_s_aware_nodelay"
        private const val KEY_NON_CODED_SPLIT = "tune_s_non_coded_split_bytes"

        fun decode(bytes: ByteArray): SyncTuning? {
            if (bytes.size != WIRE_SIZE) return null
            val buf = ByteBuffer.wrap(bytes)
            if ((buf.get().toInt() and 0xff) != WIRE_VERSION) return null
            val flags = buf.get().toInt() and 0xff
            fun u8() = buf.get().toInt() and 0xff
            fun u16() = buf.short.toInt() and 0xffff
            return SyncTuning(
                heartbeatIdleSec = u8(),
                heartbeatResponseSec = u8(),
                codedHeartbeatResponseSec = u8(),
                heartbeatMaxMisses = u8(),
                codedHeartbeatMaxMisses = u8(),
                recoveryWindowSec = u16(),
                writeStallSec = u8(),
                codedWriteStallSec = u8(),
                codedPhy = u8(),
                codedTcpSplitMode = TcpSplitMode.fromWire(u8()),
                codedTcpMaxBytes = u16(),
                codedTcpMinBytes = u16(),
                codedTcpTrimBytes = u8(),
                codedQueueMaxPackets = u8(),
                codedQueueAdaptive = (flags and FLAG_QUEUE_ADAPTIVE) != 0,
                codedQueueMaxKb = u8(),
                codedQueueMinKb = u8(),
                codedAckPriority = (flags and FLAG_ACK_PRIORITY) != 0,
                codedAckGroupMax = u8(),
                classicBatchBytes = u16(),
                classicCoalesceTenthsMs = u8(),
                classicAckGroupMax = u8(),
                btMaxRecordBytes = u16(),
                awareTcpNoDelay = (flags and FLAG_AWARE_NODELAY) != 0,
                nonCodedDownloadSplitBytes = u16(),
                syncedVpnMtu = u16()
            ).sanitized()
        }

        fun load(prefs: SharedPreferences) = SyncTuning(
            heartbeatIdleSec = prefs.getInt(KEY_HB_IDLE, DEFAULT.heartbeatIdleSec),
            heartbeatResponseSec = prefs.getInt(KEY_HB_RESP, DEFAULT.heartbeatResponseSec),
            codedHeartbeatResponseSec = prefs.getInt(KEY_CODED_HB_RESP, DEFAULT.codedHeartbeatResponseSec),
            heartbeatMaxMisses = prefs.getInt(KEY_HB_MISSES, DEFAULT.heartbeatMaxMisses),
            codedHeartbeatMaxMisses = prefs.getInt(KEY_CODED_HB_MISSES, DEFAULT.codedHeartbeatMaxMisses),
            recoveryWindowSec = prefs.getInt(KEY_RECOVERY_WINDOW, DEFAULT.recoveryWindowSec),
            writeStallSec = prefs.getInt(KEY_WRITE_STALL, DEFAULT.writeStallSec),
            codedWriteStallSec = prefs.getInt(KEY_CODED_WRITE_STALL, DEFAULT.codedWriteStallSec),
            codedPhy = prefs.getInt(KEY_CODED_PHY, DEFAULT.codedPhy),
            codedTcpSplitMode = TcpSplitMode.fromName(prefs.getString(KEY_CODED_SPLIT_MODE, null)),
            codedTcpMaxBytes = prefs.getInt(KEY_CODED_TCP_MAX, DEFAULT.codedTcpMaxBytes),
            codedTcpMinBytes = prefs.getInt(KEY_CODED_TCP_MIN, DEFAULT.codedTcpMinBytes),
            codedTcpTrimBytes = prefs.getInt(KEY_CODED_TCP_TRIM, DEFAULT.codedTcpTrimBytes),
            codedQueueMaxPackets = prefs.getInt(KEY_CODED_Q_PACKETS, DEFAULT.codedQueueMaxPackets),
            codedQueueAdaptive = prefs.getBoolean(KEY_CODED_Q_ADAPTIVE, DEFAULT.codedQueueAdaptive),
            codedQueueMaxKb = prefs.getInt(KEY_CODED_Q_MAX_KB, DEFAULT.codedQueueMaxKb),
            codedQueueMinKb = prefs.getInt(KEY_CODED_Q_MIN_KB, DEFAULT.codedQueueMinKb),
            codedAckPriority = prefs.getBoolean(KEY_CODED_ACK_PRIORITY, DEFAULT.codedAckPriority),
            codedAckGroupMax = prefs.getInt(KEY_CODED_ACK_GROUP, DEFAULT.codedAckGroupMax),
            classicBatchBytes = prefs.getInt(KEY_CLASSIC_BATCH, DEFAULT.classicBatchBytes),
            classicCoalesceTenthsMs = prefs.getInt(KEY_CLASSIC_COALESCE, DEFAULT.classicCoalesceTenthsMs),
            classicAckGroupMax = prefs.getInt(KEY_CLASSIC_ACK_GROUP, DEFAULT.classicAckGroupMax),
            btMaxRecordBytes = prefs.getInt(KEY_BT_MAX_RECORD, DEFAULT.btMaxRecordBytes),
            awareTcpNoDelay = prefs.getBoolean(KEY_AWARE_NODELAY, DEFAULT.awareTcpNoDelay),
            nonCodedDownloadSplitBytes = prefs.getInt(KEY_NON_CODED_SPLIT, DEFAULT.nonCodedDownloadSplitBytes)
        ).sanitized()

        fun reset(prefs: SharedPreferences) {
            prefs.edit()
                .remove(KEY_HB_IDLE)
                .remove(KEY_HB_RESP)
                .remove(KEY_CODED_HB_RESP)
                .remove(KEY_HB_MISSES)
                .remove(KEY_CODED_HB_MISSES)
                .remove(KEY_RECOVERY_WINDOW)
                .remove(KEY_WRITE_STALL)
                .remove(KEY_CODED_WRITE_STALL)
                .remove(KEY_CODED_PHY)
                .remove(KEY_CODED_SPLIT_MODE)
                .remove(KEY_CODED_TCP_MAX)
                .remove(KEY_CODED_TCP_MIN)
                .remove(KEY_CODED_TCP_TRIM)
                .remove(KEY_CODED_Q_PACKETS)
                .remove(KEY_CODED_Q_ADAPTIVE)
                .remove(KEY_CODED_Q_MAX_KB)
                .remove(KEY_CODED_Q_MIN_KB)
                .remove(KEY_CODED_ACK_PRIORITY)
                .remove(KEY_CODED_ACK_GROUP)
                .remove(KEY_CLASSIC_BATCH)
                .remove(KEY_CLASSIC_COALESCE)
                .remove(KEY_CLASSIC_ACK_GROUP)
                .remove(KEY_BT_MAX_RECORD)
                .remove(KEY_AWARE_NODELAY)
                .remove(KEY_NON_CODED_SPLIT)
                .apply()
        }
    }
}
