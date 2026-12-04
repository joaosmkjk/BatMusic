package com.batmusic.app.audio

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.log10
import kotlin.math.max
import kotlin.math.sin

/**
 * Independent offline validation for the real-time 4x limiter and the
 * mono/stereo BS.1770-style loudness meter. The reference is intentionally
 * slow and test-only; it must never be moved into the playback callback.
 */
class BatAudioMeasurementValidationTest {
    @Test
    fun limiterFourTimesDetectorIsComparedWithIndependentThirtyTwoTimesReference() {
        val sampleRates = intArrayOf(44_100, 48_000, 96_000)
        var worstOutputExcessDb = Double.NEGATIVE_INFINITY
        var worstCase = ""

        for (rate in sampleRates) {
            val frames = rate / 2
            val cases = ArrayList<Pair<String, FloatArray>>()
            for (phaseIndex in 0 until 8) {
                val phase = phaseIndex * PI / 4.0
                cases += "sine_${phaseIndex}" to FloatArray(frames) { i ->
                    (1.35 * sin(2.0 * PI * 0.231 * i + phase)).toFloat()
                }
            }
            cases += "transients" to FloatArray(frames) { i ->
                when (i % 4_097) {
                    0 -> 1.4f
                    1 -> -1.1f
                    2 -> 0.8f
                    else -> 0f
                }
            }
            cases += "music_like" to FloatArray(frames) { i ->
                val t = i.toDouble() / rate
                (0.55 * sin(2.0 * PI * 61.0 * t + 0.17) +
                    0.36 * sin(2.0 * PI * 997.0 * t + 1.13) +
                    0.24 * sin(2.0 * PI * 6_113.0 * t + 2.21) +
                    0.15 * sin(2.0 * PI * 12_317.0 * t + 0.71)).toFloat()
            }

            for ((name, input) in cases) {
                val output = runLimiter(rate, input)
                val referencePeak = truePeakReference(input = output, oversample = 32)
                val outputDbtp = 20.0 * log10(referencePeak.coerceAtLeast(1e-12))
                val excess = outputDbtp - TARGET_CEILING_DBTP
                if (excess > worstOutputExcessDb) {
                    worstOutputExcessDb = excess
                    worstCase = "${rate}Hz/$name"
                }
                println(
                    "TP_REFERENCE rate=$rate case=$name reference32x_dbTP=" +
                        "${"%.4f".format(java.util.Locale.US, outputDbtp)} " +
                        "ceiling_excess_db=${"%.4f".format(java.util.Locale.US, excess)}"
                )
            }
        }

        println(
            "TP_REFERENCE_SUMMARY worst_case=$worstCase " +
                "worst_ceiling_excess_db=${"%.4f".format(java.util.Locale.US, worstOutputExcessDb)}"
        )
        assertTrue(
            "4x limiter exceeded -1 dBTP by ${worstOutputExcessDb} dB at $worstCase",
            worstOutputExcessDb <= 0.10
        )
    }

    @Test
    fun productionFourTimesInterpolatorUnderReadIsMeasuredAgainstThirtyTwoTimesReference() {
        val sampleRates = intArrayOf(44_100, 48_000, 96_000)
        var worstUnderReadDb = 0.0
        var worstCase = ""
        var worstOffline8xUnderReadDb = 0.0
        var worstOffline8xCase = ""

        for (rate in sampleRates) {
            val frames = rate / 10
            val cases = ArrayList<Pair<String, FloatArray>>()
            for (phaseIndex in 0 until 8) {
                val phase = phaseIndex * PI / 4.0
                cases += "sine_${phaseIndex}" to FloatArray(frames) { i ->
                    (0.92 * sin(2.0 * PI * 0.231 * i + phase)).toFloat()
                }
            }
            cases += "transients" to FloatArray(frames) { i ->
                when (i % 997) {
                    0 -> 1.4f
                    1 -> -1.1f
                    2 -> 0.8f
                    else -> 0f
                }
            }
            cases += "music_like" to FloatArray(frames) { i ->
                val t = i.toDouble() / rate
                (0.55 * sin(2.0 * PI * 61.0 * t + 0.17) +
                    0.36 * sin(2.0 * PI * 997.0 * t + 1.13) +
                    0.24 * sin(2.0 * PI * 6_113.0 * t + 2.21) +
                    0.15 * sin(2.0 * PI * 12_317.0 * t + 0.71)).toFloat()
            }

            for ((name, samples) in cases) {
                val fourX = truePeakFourXProductionTaps(samples)
                val reference8x = truePeakReference(samples, oversample = 8)
                val reference32x = truePeakReference(samples, oversample = 32)
                val underReadDb = 20.0 * log10(reference32x / fourX.coerceAtLeast(1e-12))
                val offline8xUnderReadDb = 20.0 * log10(reference32x / reference8x.coerceAtLeast(1e-12))
                if (underReadDb > worstUnderReadDb) {
                    worstUnderReadDb = underReadDb
                    worstCase = "${rate}Hz/$name"
                }
                if (offline8xUnderReadDb > worstOffline8xUnderReadDb) {
                    worstOffline8xUnderReadDb = offline8xUnderReadDb
                    worstOffline8xCase = "${rate}Hz/$name"
                }
            }
        }

        println(
            "TP_UNDERREAD_4X worst_underread_db=${"%.4f".format(java.util.Locale.US, worstUnderReadDb)} " +
                "case=$worstCase reference=32x"
        )
        println(
            "TP_UNDERREAD_OFFLINE_8X worst_underread_db=${"%.4f".format(java.util.Locale.US, worstOffline8xUnderReadDb)} " +
                "case=$worstOffline8xCase reference=32x"
        )
        assertTrue(
            "offline 8x estimator under-read exceeded 0.20 dB: $worstOffline8xUnderReadDb dB at $worstOffline8xCase",
            worstOffline8xUnderReadDb <= 0.20
        )
        assertTrue(
            "4x detector under-read exceeded 0.75 dB: $worstUnderReadDb dB at $worstCase",
            worstUnderReadDb <= 0.75
        )
    }

    /** Test-side direct implementation using the exact production FIR coefficients. */
    private fun truePeakFourXProductionTaps(input: FloatArray): Double {
        var peak = input.maxOf { abs(it.toDouble()) }
        for (base in 8 until input.size - 8) {
            for (phase in 0 until 4) {
                var interpolated = 0.0
                for (tap in 0 until 16) {
                    val sampleIndex = base - 7 + tap
                    interpolated += input[sampleIndex].toDouble() *
                        LookaheadTruePeakLimiter.interpolationCoefficientForTest(phase, tap)
                }
                peak = max(peak, abs(interpolated))
            }
        }
        return peak
    }

    @Test
    fun loudnessLevelScalingIsConsistentForMonoAndStereo() {
        val rate = 48_000
        val monoQuiet = sine(rate, 3, 1, 0.1)
        val monoLoud = sine(rate, 3, 1, 0.2)
        val stereoQuiet = sine(rate, 3, 2, 0.1)
        val stereoLoud = sine(rate, 3, 2, 0.2)

        val monoDelta = measureLufs(rate, 1, monoLoud) - measureLufs(rate, 1, monoQuiet)
        val stereoDelta = measureLufs(rate, 2, stereoLoud) - measureLufs(rate, 2, stereoQuiet)
        val stereoOffset = measureLufs(rate, 2, stereoQuiet) - measureLufs(rate, 1, monoQuiet)

        println("LOUDNESS_LEVEL mono_double_amplitude_delta_lu=$monoDelta")
        println("LOUDNESS_LEVEL stereo_double_amplitude_delta_lu=$stereoDelta")
        println("LOUDNESS_LEVEL stereo_vs_mono_identical_channels_lu=$stereoOffset")

        assertEquals(20.0 * log10(2.0), monoDelta.toDouble(), 0.15)
        assertEquals(20.0 * log10(2.0), stereoDelta.toDouble(), 0.15)
        assertEquals(10.0 * log10(2.0), stereoOffset.toDouble(), 0.15)
    }

    @Test
    fun absoluteGateRejectsSignalBelowMinusSeventyLufs() {
        val rate = 48_000
        val belowGate = sine(rate, 3, 1, 0.00001)
        val measured = measureLufs(rate, 1, belowGate)
        println("LOUDNESS_GATE below_absolute_gate_integrated_lufs=$measured")
        assertEquals(LoudnessMeter.SILENCE_LUFS, measured, 0.01f)
    }

    @Test
    fun relativeGateRejectsQuietProgramSegment() {
        val rate = 48_000
        val loudSegment = sine(rate, 3, 1, 0.1)
        val quietSegment = sine(rate, 3, 1, 0.001)
        val combined = loudSegment + quietSegment
        val loudOnly = measureLufs(rate, 1, loudSegment)
        val gatedCombined = measureLufs(rate, 1, combined)
        println("LOUDNESS_GATE loud_only_lufs=$loudOnly combined_gated_lufs=$gatedCombined")
        assertEquals(loudOnly.toDouble(), gatedCombined.toDouble(), 0.25)
    }

    private fun runLimiter(sampleRate: Int, input: FloatArray): FloatArray {
        val limiter = LookaheadTruePeakLimiter(
            sampleRate = sampleRate,
            channels = 1,
            ceiling = 0.8912509f,
            marginDb = 0.5f,
            lookaheadMs = 1f,
            releaseMs = 120f
        )
        val output = FloatArray(input.size + limiter.latencyFrames + 8)
        val rawOutput = IntArray(output.size)
        val bypassed = BooleanArray(output.size)
        val inputFrame = FloatArray(1)
        val rawInput = IntArray(1)
        var written = 0

        for (sample in input) {
            inputFrame[0] = sample
            rawInput[0] = sample.toRawBits()
            if (limiter.processFrame(
                    inputFrame, 0, rawInput, true, true,
                    output, rawOutput, written, bypassed, written
                )
            ) {
                written++
            }
        }

        val tail = FloatArray(output.size)
        val tailRaw = IntArray(output.size)
        val tailBypassed = BooleanArray(output.size)
        val drained = limiter.drain(tail, tailRaw, tailBypassed)
        tail.copyInto(output, destinationOffset = written, startIndex = 0, endIndex = drained)
        written += drained
        assertEquals("limiter must preserve frame count", input.size, written)
        return output.copyOf(written)
    }

    /** High-quality 32x Blackman-windowed sinc reconstruction, test-only. */
    private fun truePeakReference(input: FloatArray, oversample: Int): Double {
        val halfLength = 48
        var peak = input.maxOf { abs(it.toDouble()) }
        for (base in halfLength until input.size - halfLength) {
            for (phase in 1 until oversample) {
                val fraction = phase.toDouble() / oversample
                var sum = 0.0
                var weightSum = 0.0
                for (tap in -halfLength + 1..halfLength) {
                    val distance = fraction - tap
                    val normalized = distance / halfLength
                    if (abs(normalized) >= 1.0) continue
                    val window = 0.42 + 0.5 * cos(PI * normalized) +
                        0.08 * cos(2.0 * PI * normalized)
                    val sinc = if (abs(distance) < 1e-12) 1.0 else sin(PI * distance) / (PI * distance)
                    val weight = window * sinc
                    sum += input[base + tap] * weight
                    weightSum += weight
                }
                peak = max(peak, abs(sum / weightSum))
            }
        }
        return peak
    }

    private fun sine(rate: Int, seconds: Int, channels: Int, amplitude: Double): FloatArray {
        val frames = rate * seconds
        return FloatArray(frames * channels) { index ->
            val frame = index / channels
            (amplitude * sin(2.0 * PI * 997.0 * frame / rate)).toFloat()
        }
    }

    private fun measureLufs(rate: Int, channels: Int, samples: FloatArray): Float {
        val meter = LoudnessMeter(rate, channels)
        meter.process(samples)
        return meter.integratedLufs
    }

    private companion object {
        const val TARGET_CEILING_DBTP = -1.0
    }
}
