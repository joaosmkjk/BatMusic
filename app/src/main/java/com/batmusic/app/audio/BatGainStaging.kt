package com.batmusic.app.audio

import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.exp
import kotlin.math.hypot
import kotlin.math.log10
import kotlin.math.max
import kotlin.math.min
import kotlin.math.pow
import kotlin.math.sin
import kotlin.math.sqrt

internal data class BatGainStagingPlan(
    val estimatedPositiveStackDb: Float,
    val headroomDb: Float,
    val inputGainDb: Float,
    val maxEqResponseDb: Float = 0f,
    val predictedTruePeakDbtp: Float = 0f
)

internal object BatGainStaging {
    private val bandHz = floatArrayOf(31f, 62f, 125f, 250f, 500f, 1_000f, 2_000f, 4_000f, 8_000f, 16_000f)

    fun plan(settings: BatAudioSettings, sampleRate: Int = 48_000): BatGainStagingPlan {
        if (!settings.enabled) return BatGainStagingPlan(0f, 0f, 0f)
        return if (settings.advancedGainStagingEnabled && sampleRate >= 8_000) {
            adaptivePlan(settings, sampleRate)
        } else {
            legacyPlan(settings)
        }
    }

    /** Original v2 budget. Kept unchanged for default/A-B compatibility. */
    private fun legacyPlan(settings: BatAudioSettings): BatGainStagingPlan {
        val preGainDb = settings.preGainDb.takeIf { it.isFinite() }?.coerceIn(0f, 24f) ?: 0f
        val maxEqDb = if (settings.equalizerEnabled) {
            settings.bandGainsDb.asSequence()
                .filter { it.isFinite() }
                .map { it.coerceIn(-12f, 12f) }
                .filter { it > 0f }
                .sum()
                .coerceAtMost(24f)
        } else 0f
        val bassDb = settings.bassBoost.coerceIn(0, 100) * 0.12f
        val boostMakeupDb = (settings.batBoost.coerceIn(100, 200) - 100) / 100f * 6.0206f
        val compressorMakeupDb = if (settings.compressorEnabled) {
            settings.compressorMakeupDb.takeIf { it.isFinite() }?.coerceIn(-12f, 12f)?.coerceAtLeast(0f) ?: 0f
        } else 0f
        val stack = (preGainDb + maxEqDb + bassDb + boostMakeupDb + compressorMakeupDb).coerceAtMost(60f)
        val boostAmount = (settings.batBoost.coerceIn(100, 200) - 100) / 100f
        val headroom = max(0f, stack - 7f) * (0.35f + boostAmount * 0.25f)
        return BatGainStagingPlan(stack, headroom, preGainDb - headroom)
    }

    /**
     * Peak-aware budget using the measured source true peak and the maximum
     * magnitude of the complete EQ/shelf cascade. Called only when settings
     * are published/configured, never from queueInput().
     */
    private fun adaptivePlan(settings: BatAudioSettings, sampleRate: Int): BatGainStagingPlan {
        val preGainDb = settings.preGainDb.takeIf { it.isFinite() }?.coerceIn(0f, 24f) ?: 0f
        val eqResponseDb = maximumCombinedEqResponseDb(settings, sampleRate)
        val boostDb = (settings.batBoost.coerceIn(100, 200) - 100) / 100f * 6.0206f
        val makeupDb = if (settings.compressorEnabled) {
            settings.compressorMakeupDb.takeIf { it.isFinite() }?.coerceIn(-12f, 12f) ?: 0f
        } else 0f
        val normalizationDb = if (settings.normalizationEnabled) {
            val maxPositive = settings.normalizationMaxPositiveGainDb.takeIf { it.isFinite() }?.coerceIn(0f, 12f) ?: 6f
            val maxCut = settings.normalizationMaxCutDb.takeIf { it.isFinite() }?.coerceIn(-24f, 0f) ?: -12f
            settings.normalizationGainDb.takeIf { it.isFinite() }?.coerceIn(maxCut, maxPositive) ?: 0f
        } else 0f
        val stack = (preGainDb + eqResponseDb + boostDb + makeupDb + normalizationDb).coerceIn(-24f, 72f)
        // Missing analysis is treated as a full-scale source, never as permission
        // to add gain. The final true-peak limiter remains the last safety stage.
        val sourcePeakDbtp = settings.trackTruePeakDbtp
            ?.takeIf { it.isFinite() }?.coerceIn(-120f, 12f) ?: 0f
        val transientMargin = settings.transientMarginDb.takeIf { it.isFinite() }?.coerceIn(0f, 6f) ?: 0.5f
        val uncertaintyMargin = settings.uncertaintyMarginDb.takeIf { it.isFinite() }?.coerceIn(0f, 6f) ?: 0.5f
        val ceiling = settings.normalizationTruePeakCeilingDbtp
            .takeIf { it.isFinite() }?.coerceIn(-6f, -0.1f) ?: -1.5f
        val predictedBeforeHeadroom = sourcePeakDbtp + stack + transientMargin + uncertaintyMargin
        val headroom = max(0f, predictedBeforeHeadroom - ceiling)
        return BatGainStagingPlan(
            estimatedPositiveStackDb = stack,
            headroomDb = headroom,
            inputGainDb = preGainDb - headroom,
            maxEqResponseDb = eqResponseDb,
            predictedTruePeakDbtp = predictedBeforeHeadroom - headroom
        )
    }

    private data class Biquad(
        val b0: Double, val b1: Double, val b2: Double,
        val a1: Double, val a2: Double
    )

    private fun maximumCombinedEqResponseDb(settings: BatAudioSettings, sampleRate: Int): Float {
        val cascade = ArrayList<Biquad>(11)
        val bassDb = settings.bassBoost.coerceIn(0, 100) * 0.12
        if (bassDb > 0.01) cascade += lowShelf(95.0, bassDb, sampleRate.toDouble())
        if (settings.equalizerEnabled) {
            for (index in bandHz.indices) {
                val gain = settings.bandGainsDb.getOrElse(index) { 0f }
                    .takeIf { it.isFinite() }?.coerceIn(-12f, 12f)?.toDouble() ?: 0.0
                if (abs(gain) > 0.01) {
                    val frequency = bandHz[index].toDouble().coerceIn(1.0, sampleRate * 0.45)
                    cascade += peaking(frequency, gain, sampleRate.toDouble())
                }
            }
        }
        if (cascade.isEmpty()) return 0f
        val maximumFrequency = min(20_000.0, sampleRate * 0.45)
        var maximumDb = 0.0
        // Log-spaced sweep resolves broad overlapping EQ peaks without an audio-thread cost.
        for (step in 0..256) {
            val frequency = 20.0 * (maximumFrequency / 20.0).pow(step / 256.0)
            var responseDb = 0.0
            for (filter in cascade) responseDb += magnitudeDb(filter, frequency, sampleRate.toDouble())
            if (responseDb > maximumDb) maximumDb = responseDb
        }
        return maximumDb.coerceAtLeast(0.0).toFloat()
    }

    private fun peaking(frequency: Double, gainDb: Double, sampleRate: Double): Biquad {
        val a = 10.0.pow(gainDb / 40.0)
        val w = 2.0 * PI * frequency / sampleRate
        val alpha = sin(w) / 2.0 // Q = 1, matching BatAudioProcessor.peaking()
        val c = cos(w)
        val a0 = 1.0 + alpha / a
        return Biquad(
            (1.0 + alpha * a) / a0,
            (-2.0 * c) / a0,
            (1.0 - alpha * a) / a0,
            (-2.0 * c) / a0,
            (1.0 - alpha / a) / a0
        )
    }

    private fun lowShelf(frequency: Double, gainDb: Double, sampleRate: Double): Biquad {
        val a = 10.0.pow(gainDb / 40.0)
        val w = 2.0 * PI * frequency / sampleRate
        val c = cos(w)
        val s = sin(w)
        val alpha = s * 0.5 * sqrt(2.0)
        val root = 2.0 * sqrt(a) * alpha
        val a0 = (a + 1.0) + (a - 1.0) * c + root
        return Biquad(
            (a * ((a + 1.0) - (a - 1.0) * c + root)) / a0,
            (2.0 * a * ((a - 1.0) - (a + 1.0) * c)) / a0,
            (a * ((a + 1.0) - (a - 1.0) * c - root)) / a0,
            (-2.0 * ((a - 1.0) + (a + 1.0) * c)) / a0,
            (((a + 1.0) + (a - 1.0) * c - root)) / a0
        )
    }

    private fun magnitudeDb(filter: Biquad, frequency: Double, sampleRate: Double): Double {
        val phase = 2.0 * PI * frequency / sampleRate
        val c1 = cos(phase)
        val s1 = sin(phase)
        val c2 = cos(2.0 * phase)
        val s2 = sin(2.0 * phase)
        val numerator = hypot(
            filter.b0 + filter.b1 * c1 + filter.b2 * c2,
            -filter.b1 * s1 - filter.b2 * s2
        )
        val denominator = hypot(
            1.0 + filter.a1 * c1 + filter.a2 * c2,
            -filter.a1 * s1 - filter.a2 * s2
        ).coerceAtLeast(1e-15)
        return 20.0 * log10((numerator / denominator).coerceAtLeast(1e-15))
    }
}
