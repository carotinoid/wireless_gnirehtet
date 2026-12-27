package io.github.carotinoid.wgni

internal enum class PresetTransport {
    AWARE,
    CLASSIC,
    CODED
}

internal data class TuningPreset(
    val id: String,
    val transport: PresetTransport,
    val titleRes: Int,
    val summaryRes: Int,
    val detailRes: Int,
    val isDefault: Boolean = false,
    private val applyTransform: (SyncTuning) -> SyncTuning,
    private val matcher: (SyncTuning) -> Boolean
) {
    fun applyTo(current: SyncTuning): SyncTuning = applyTransform(current.sanitized()).sanitized()

    fun matches(current: SyncTuning): Boolean = matcher(current.sanitized())
}

// Presets derived from wgni-simulator multi-scenario regression and leave-one-out ablation.
// Each preset modifies only parameters verified to improve its target RF scenario while
// leaving unrelated transport and zero-effect parameters untouched.
internal object TuningPresets {
    val AWARE_DEFAULT = TuningPreset(
        id = "aware_default",
        transport = PresetTransport.AWARE,
        titleRes = R.string.tune_preset_aware_default_title,
        summaryRes = R.string.tune_preset_aware_default_summary,
        detailRes = R.string.tune_preset_aware_default_detail,
        isDefault = true,
        applyTransform = { s ->
            s.copy(
                awareTcpNoDelay = SyncTuning.DEFAULT.awareTcpNoDelay,
                nonCodedDownloadSplitBytes = SyncTuning.DEFAULT.nonCodedDownloadSplitBytes
            )
        },
        matcher = { s ->
            s.awareTcpNoDelay == SyncTuning.DEFAULT.awareTcpNoDelay &&
                s.nonCodedDownloadSplitBytes == SyncTuning.DEFAULT.nonCodedDownloadSplitBytes
        }
    )

    val AWARE_BULK = TuningPreset(
        id = "aware_bulk",
        transport = PresetTransport.AWARE,
        titleRes = R.string.tune_preset_aware_bulk_title,
        summaryRes = R.string.tune_preset_aware_bulk_summary,
        detailRes = R.string.tune_preset_aware_bulk_detail,
        applyTransform = { s ->
            s.copy(
                awareTcpNoDelay = false,
                nonCodedDownloadSplitBytes = 0
            )
        },
        matcher = { s ->
            !s.awareTcpNoDelay && s.nonCodedDownloadSplitBytes == 0
        }
    )

    val AWARE_WALL_EDGE = TuningPreset(
        id = "aware_wall_edge",
        transport = PresetTransport.AWARE,
        titleRes = R.string.tune_preset_aware_edge_title,
        summaryRes = R.string.tune_preset_aware_edge_summary,
        detailRes = R.string.tune_preset_aware_edge_detail,
        applyTransform = { s ->
            s.copy(
                awareTcpNoDelay = true,
                nonCodedDownloadSplitBytes = 768
            )
        },
        matcher = { s ->
            s.awareTcpNoDelay && s.nonCodedDownloadSplitBytes == 768
        }
    )

    val CLASSIC_DEFAULT = TuningPreset(
        id = "classic_default",
        transport = PresetTransport.CLASSIC,
        titleRes = R.string.tune_preset_classic_default_title,
        summaryRes = R.string.tune_preset_classic_default_summary,
        detailRes = R.string.tune_preset_classic_default_detail,
        isDefault = true,
        applyTransform = { s ->
            s.copy(
                classicBatchBytes = SyncTuning.DEFAULT.classicBatchBytes,
                classicCoalesceTenthsMs = SyncTuning.DEFAULT.classicCoalesceTenthsMs,
                classicAckGroupMax = SyncTuning.DEFAULT.classicAckGroupMax,
                nonCodedDownloadSplitBytes = SyncTuning.DEFAULT.nonCodedDownloadSplitBytes
            )
        },
        matcher = { s ->
            s.classicBatchBytes == SyncTuning.DEFAULT.classicBatchBytes &&
                s.classicCoalesceTenthsMs == SyncTuning.DEFAULT.classicCoalesceTenthsMs &&
                s.classicAckGroupMax == SyncTuning.DEFAULT.classicAckGroupMax &&
                s.nonCodedDownloadSplitBytes == SyncTuning.DEFAULT.nonCodedDownloadSplitBytes
        }
    )

    val CLASSIC_HIGH_THROUGHPUT = TuningPreset(
        id = "classic_high_throughput",
        transport = PresetTransport.CLASSIC,
        titleRes = R.string.tune_preset_classic_throughput_title,
        summaryRes = R.string.tune_preset_classic_throughput_summary,
        detailRes = R.string.tune_preset_classic_throughput_detail,
        applyTransform = { s ->
            s.copy(
                classicBatchBytes = 12288,
                classicCoalesceTenthsMs = 0,
                classicAckGroupMax = 9,
                nonCodedDownloadSplitBytes = 0
            )
        },
        matcher = { s ->
            s.classicBatchBytes == 12288 &&
                s.classicCoalesceTenthsMs == 0 &&
                s.classicAckGroupMax == 9 &&
                s.nonCodedDownloadSplitBytes == 0
        }
    )

    val CLASSIC_LOW_LATENCY = TuningPreset(
        id = "classic_low_latency",
        transport = PresetTransport.CLASSIC,
        titleRes = R.string.tune_preset_classic_latency_title,
        summaryRes = R.string.tune_preset_classic_latency_summary,
        detailRes = R.string.tune_preset_classic_latency_detail,
        applyTransform = { s ->
            s.copy(
                classicBatchBytes = 8192,
                classicCoalesceTenthsMs = 0,
                classicAckGroupMax = 4,
                nonCodedDownloadSplitBytes = 0
            )
        },
        matcher = { s ->
            s.classicBatchBytes == 8192 &&
                s.classicCoalesceTenthsMs == 0 &&
                s.classicAckGroupMax == 4 &&
                s.nonCodedDownloadSplitBytes == 0
        }
    )

    val CLASSIC_WALL_EDGE = TuningPreset(
        id = "classic_wall_edge",
        transport = PresetTransport.CLASSIC,
        titleRes = R.string.tune_preset_classic_edge_title,
        summaryRes = R.string.tune_preset_classic_edge_summary,
        detailRes = R.string.tune_preset_classic_edge_detail,
        applyTransform = { s ->
            s.copy(
                classicBatchBytes = SyncTuning.DEFAULT.classicBatchBytes,
                classicCoalesceTenthsMs = SyncTuning.DEFAULT.classicCoalesceTenthsMs,
                classicAckGroupMax = SyncTuning.DEFAULT.classicAckGroupMax,
                nonCodedDownloadSplitBytes = 768
            )
        },
        matcher = { s ->
            s.classicBatchBytes == SyncTuning.DEFAULT.classicBatchBytes &&
                s.classicCoalesceTenthsMs == SyncTuning.DEFAULT.classicCoalesceTenthsMs &&
                s.classicAckGroupMax == SyncTuning.DEFAULT.classicAckGroupMax &&
                s.nonCodedDownloadSplitBytes == 768
        }
    )

    val CODED_DEFAULT = TuningPreset(
        id = "coded_default",
        transport = PresetTransport.CODED,
        titleRes = R.string.tune_preset_coded_default_title,
        summaryRes = R.string.tune_preset_coded_default_summary,
        detailRes = R.string.tune_preset_coded_default_detail,
        isDefault = true,
        applyTransform = { s ->
            s.copy(
                codedPhy = SyncTuning.DEFAULT.codedPhy,
                codedTcpSplitMode = SyncTuning.DEFAULT.codedTcpSplitMode,
                codedTcpMaxBytes = SyncTuning.DEFAULT.codedTcpMaxBytes,
                codedTcpMinBytes = SyncTuning.DEFAULT.codedTcpMinBytes,
                codedQueueAdaptive = SyncTuning.DEFAULT.codedQueueAdaptive,
                codedQueueMaxKb = SyncTuning.DEFAULT.codedQueueMaxKb,
                codedAckGroupMax = SyncTuning.DEFAULT.codedAckGroupMax
            )
        },
        matcher = { s ->
            s.codedPhy == SyncTuning.DEFAULT.codedPhy &&
                s.codedTcpSplitMode == SyncTuning.DEFAULT.codedTcpSplitMode &&
                s.codedTcpMaxBytes == SyncTuning.DEFAULT.codedTcpMaxBytes &&
                s.codedTcpMinBytes == SyncTuning.DEFAULT.codedTcpMinBytes &&
                s.codedQueueAdaptive == SyncTuning.DEFAULT.codedQueueAdaptive &&
                s.codedQueueMaxKb == SyncTuning.DEFAULT.codedQueueMaxKb &&
                s.codedAckGroupMax == SyncTuning.DEFAULT.codedAckGroupMax
        }
    )

    val CODED_FAST_S2 = TuningPreset(
        id = "coded_fast_s2",
        transport = PresetTransport.CODED,
        titleRes = R.string.tune_preset_coded_fast_title,
        summaryRes = R.string.tune_preset_coded_fast_summary,
        detailRes = R.string.tune_preset_coded_fast_detail,
        applyTransform = { s ->
            s.copy(
                codedPhy = 2,
                codedTcpSplitMode = SyncTuning.DEFAULT.codedTcpSplitMode,
                codedTcpMaxBytes = SyncTuning.DEFAULT.codedTcpMaxBytes,
                codedTcpMinBytes = SyncTuning.DEFAULT.codedTcpMinBytes,
                codedQueueAdaptive = SyncTuning.DEFAULT.codedQueueAdaptive,
                codedQueueMaxKb = SyncTuning.DEFAULT.codedQueueMaxKb,
                codedAckGroupMax = SyncTuning.DEFAULT.codedAckGroupMax
            )
        },
        matcher = { s ->
            s.codedPhy == 2 &&
                s.codedTcpSplitMode == SyncTuning.DEFAULT.codedTcpSplitMode &&
                s.codedTcpMaxBytes == SyncTuning.DEFAULT.codedTcpMaxBytes &&
                s.codedTcpMinBytes == SyncTuning.DEFAULT.codedTcpMinBytes &&
                s.codedQueueAdaptive == SyncTuning.DEFAULT.codedQueueAdaptive &&
                s.codedQueueMaxKb == SyncTuning.DEFAULT.codedQueueMaxKb &&
                s.codedAckGroupMax == SyncTuning.DEFAULT.codedAckGroupMax
        }
    )

    val CODED_HEAVY_WALLS = TuningPreset(
        id = "coded_heavy_walls",
        transport = PresetTransport.CODED,
        titleRes = R.string.tune_preset_coded_walls_title,
        summaryRes = R.string.tune_preset_coded_walls_summary,
        detailRes = R.string.tune_preset_coded_walls_detail,
        applyTransform = { s ->
            s.copy(
                codedPhy = 8,
                codedTcpSplitMode = TcpSplitMode.ADAPTIVE,
                codedTcpMaxBytes = 1500,
                codedTcpMinBytes = 512,
                codedQueueAdaptive = true,
                codedQueueMaxKb = 16,
                codedAckGroupMax = 9
            )
        },
        matcher = { s ->
            s.codedPhy == 8 &&
                s.codedTcpSplitMode == TcpSplitMode.ADAPTIVE &&
                s.codedTcpMaxBytes == 1500 &&
                s.codedTcpMinBytes == 512 &&
                s.codedQueueAdaptive &&
                s.codedQueueMaxKb == 16 &&
                s.codedAckGroupMax == 9
        }
    )

    val CODED_EXTREME_RANGE = TuningPreset(
        id = "coded_extreme_range",
        transport = PresetTransport.CODED,
        titleRes = R.string.tune_preset_coded_extreme_title,
        summaryRes = R.string.tune_preset_coded_extreme_summary,
        detailRes = R.string.tune_preset_coded_extreme_detail,
        applyTransform = { s ->
            s.copy(
                codedPhy = 8,
                codedTcpSplitMode = TcpSplitMode.ADAPTIVE,
                codedTcpMaxBytes = 768,
                codedTcpMinBytes = 512,
                codedQueueAdaptive = true,
                codedQueueMaxKb = 12,
                codedAckGroupMax = 9
            )
        },
        matcher = { s ->
            s.codedPhy == 8 &&
                s.codedTcpSplitMode == TcpSplitMode.ADAPTIVE &&
                s.codedTcpMaxBytes == 768 &&
                s.codedTcpMinBytes == 512 &&
                s.codedQueueAdaptive &&
                s.codedQueueMaxKb == 12 &&
                s.codedAckGroupMax == 9
        }
    )

    val ALL: List<TuningPreset> = listOf(
        AWARE_DEFAULT,
        AWARE_BULK,
        AWARE_WALL_EDGE,
        CLASSIC_DEFAULT,
        CLASSIC_HIGH_THROUGHPUT,
        CLASSIC_LOW_LATENCY,
        CLASSIC_WALL_EDGE,
        CODED_DEFAULT,
        CODED_FAST_S2,
        CODED_HEAVY_WALLS,
        CODED_EXTREME_RANGE
    )

    fun forTransport(transport: PresetTransport): List<TuningPreset> =
        ALL.filter { it.transport == transport }

    fun match(transport: PresetTransport, tuning: SyncTuning): TuningPreset? =
        forTransport(transport).firstOrNull { it.matches(tuning) }

    fun nonDefaultTransportCount(tuning: SyncTuning): Int =
        PresetTransport.entries.count { transport ->
            val matched = match(transport, tuning)
            matched == null || !matched.isDefault
        }
}
