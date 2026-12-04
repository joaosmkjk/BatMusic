package com.batmusic.app.audio

import kotlin.math.max

/** Gain budget uses measured cascade response; limiter remains final protection. */
internal data class BatGainStagingPlan(val estimatedPositiveStackDb: Float, val headroomDb: Float, val inputGainDb: Float)

internal object BatGainStaging {
    private const val DEFAULT_UNKNOWN_TRACK_GAIN_BUDGET_DB = 7f
    private const val MAX_ANALYZED_TRACK_EFFECT_GAIN_DB = 12.5f
    private const val MIN_VALID_SOURCE_TRUE_PEAK_DBTP = -60f
    fun plan(settings: BatAudioSettings, peakFilterGainDb: Float = 0f): BatGainStagingPlan {
        if (!settings.enabled) return BatGainStagingPlan(0f, 0f, 0f)
        val preGainDb = settings.preGainDb.takeIf { it.isFinite() }?.coerceIn(0f, 24f) ?: 0f
        val filterGainDb = peakFilterGainDb.takeIf { it.isFinite() }?.coerceIn(0f, 60f) ?: 0f
        val boostMakeupDb = (settings.batBoost.coerceIn(100, 300) - 100) / 100f * 6.0206f
        val compressorMakeupDb = if (settings.compressorEnabled) {
            settings.compressorMakeupDb.takeIf { it.isFinite() }?.coerceIn(-12f, 24f)?.coerceAtLeast(0f) ?: 0f
        } else 0f
        val stack = (preGainDb + filterGainDb + boostMakeupDb + compressorMakeupDb).coerceIn(0f, 96f)
        val normalizationDb = if (settings.normalizationEnabled) {
            settings.normalizationGainDb.takeIf { it.isFinite() } ?: 0f
        } else 0f
        val abMatchDb = settings.abMatchGainDb.takeIf { it.isFinite() } ?: 0f
        val combinedPostGainDb = (normalizationDb + abMatchDb).coerceIn(-12f, 6f)
        // When offline analysis is available, allocate only the true-peak headroom
        // left after the exact combined post-gain used by the processor. Keep the
        // historical 7 dB fallback for unknown sources rather than guessing peaks.
        val availableGainDb = if (settings.sourceTruePeakDbtp.isFinite() &&
            settings.sourceTruePeakDbtp in MIN_VALID_SOURCE_TRUE_PEAK_DBTP..0f) {
            (LoudnessNormalizer.TRUE_PEAK_CEILING_DBTP - settings.sourceTruePeakDbtp - combinedPostGainDb)
                .coerceIn(0f, MAX_ANALYZED_TRACK_EFFECT_GAIN_DB)
        } else {
            DEFAULT_UNKNOWN_TRACK_GAIN_BUDGET_DB
        }
        val headroom = max(0f, stack - availableGainDb)
        return BatGainStagingPlan(stack, headroom, preGainDb - headroom)
    }
}