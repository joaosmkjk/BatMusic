package com.batmusic.app.audio

import kotlin.math.max

/** Gain budget uses measured cascade response; limiter remains final protection. */
internal data class BatGainStagingPlan(val estimatedPositiveStackDb: Float, val headroomDb: Float, val inputGainDb: Float)

internal object BatGainStaging {
    fun plan(settings: BatAudioSettings, peakFilterGainDb: Float = 0f): BatGainStagingPlan {
        if (!settings.enabled) return BatGainStagingPlan(0f, 0f, 0f)
        val preGainDb = settings.preGainDb.takeIf { it.isFinite() }?.coerceIn(0f, 24f) ?: 0f
        val filterGainDb = peakFilterGainDb.takeIf { it.isFinite() }?.coerceIn(0f, 60f) ?: 0f
        val boostMakeupDb = (settings.batBoost.coerceIn(100, 300) - 100) / 100f * 6.0206f
        val compressorMakeupDb = if (settings.compressorEnabled) {
            settings.compressorMakeupDb.takeIf { it.isFinite() }?.coerceIn(-12f, 24f)?.coerceAtLeast(0f) ?: 0f
        } else 0f
        val stack = (preGainDb + filterGainDb + boostMakeupDb + compressorMakeupDb).coerceIn(0f, 96f)
        val headroom = max(0f, stack - 7f)
        return BatGainStagingPlan(stack, headroom, preGainDb - headroom)
    }
}