package com.batmusic.app.audio

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.sin

/** Streaming contract tests for the true-peak limiter core. */
class LookaheadTruePeakLimiterStreamTest {
    @Test
    fun linkedLimiterKeepsOversampledTransientBoundedAndPreservesChannelRatio() {
        val sampleRate = 48_000
        val frames = 8_192
        val left = FloatArray(frames) { frame ->
            (1.25 * sin(2.0 * PI * 12_000.0 * frame / sampleRate + PI / 4.0)).toFloat()
        }
        val right = FloatArray(frames) { left[it] * 0.5f }
        val output = runLimiter(sampleRate, left, right, intArrayOf(1, 7, 31, 128, 509, 1024))

        val peak = output.first.maxOf { abs(it) }
        val outputTruePeakDbtp = measureTruePeakDbtp(output.first, output.second, sampleRate)
        assertTrue("Limiter gain must be reduced for the over-ceiling signal", output.third > 0f && output.third < 0.999999f)
        assertTrue("Output sample peak should remain below the configured ceiling", peak <= 0.8912509f)
        assertTrue(
            "48-tap output true peak should remain below the configured ceiling with tolerance",
            outputTruePeakDbtp <= 20.0 * kotlin.math.log10(0.8912509) + 0.1
        )
        for (index in 0 until frames) {
            if (abs(output.first[index]) > 1e-5f) {
                assertEquals("Linked channels must share gain", output.first[index] * 0.5f, output.second[index], 2e-5f)
            }
        }
    }

    @Test
    fun linkedLimiterKeepsOversampledTransientBoundedAcrossSampleRates() {
        for (sampleRate in intArrayOf(44_100, 48_000, 96_000)) {
            val frames = 4_096
            val left = FloatArray(frames) { frame ->
                (1.25 * sin(2.0 * PI * (sampleRate * 0.25) * frame / sampleRate + PI / 4.0)).toFloat()
            }
            val right = FloatArray(frames) { left[it] * 0.65f }
            val output = runLimiter(sampleRate, left, right, intArrayOf(1, 13, 127, 509, 1024))

            assertTrue(
                "Limiter must reduce gain for an over-ceiling transient at ${sampleRate} Hz",
                output.third > 0f && output.third < 0.999999f
            )
            assertTrue(
                "Sample peak must remain below the configured ceiling at ${sampleRate} Hz",
                output.first.maxOf { abs(it) } <= 0.8912509f
            )
            assertTrue(
                "Oversampled output true peak must remain bounded at ${sampleRate} Hz",
                measureTruePeakDbtp(output.first, output.second, sampleRate) <=
                    20.0 * kotlin.math.log10(0.8912509) + 0.1
            )
            for (index in 0 until frames) {
                if (abs(output.first[index]) > 1e-5f) {
                    assertEquals(
                        "Linked channel gain must remain consistent at ${sampleRate} Hz",
                        output.first[index] * 0.65f,
                        output.second[index],
                        2e-5f
                    )
                }
            }
        }
    }

    @Test
    fun outputIsIndependentOfInputBlockPartitionAndEosDrainEmitsTail() {
        val sampleRate = 48_000
        val frames = 5_000
        val left = FloatArray(frames) { frame ->
            val carrier = sin(2.0 * PI * 997.0 * frame / sampleRate)
            val burst = if (frame in 1_700..2_100) 1.15 else 0.25
            (carrier * burst).toFloat()
        }
        val right = FloatArray(frames) { left[it] * 0.7f }

        val whole = runLimiter(sampleRate, left, right, intArrayOf(frames))
        val split = runLimiter(sampleRate, left, right, intArrayOf(1, 19, 257, 3, 511, 1024, 2, 67))

        assertEquals("Whole-stream processing must emit every real frame", frames, whole.first.size)
        assertEquals("Partitioned processing must emit every real frame", frames, split.first.size)
        assertTrue("Whole-stream output true peak must remain bounded",
            measureTruePeakDbtp(whole.first, whole.second, sampleRate) <= 20.0 * kotlin.math.log10(0.8912509) + 0.1)
        assertTrue("Partitioned output true peak must remain bounded",
            measureTruePeakDbtp(split.first, split.second, sampleRate) <= 20.0 * kotlin.math.log10(0.8912509) + 0.1)
        for (index in 0 until frames) {
            assertEquals("Block boundaries must not change left-channel PCM", whole.first[index], split.first[index], 1e-6f)
            assertEquals("Block boundaries must not change right-channel PCM", whole.second[index], split.second[index], 1e-6f)
        }
    }

    private fun measureTruePeakDbtp(left: FloatArray, right: FloatArray, sampleRate: Int): Double {
        val interleaved = FloatArray(left.size * 2)
        for (frame in left.indices) {
            interleaved[frame * 2] = left[frame]
            interleaved[frame * 2 + 1] = right[frame]
        }
        return OversampledTruePeakMeter(2, sampleRate).apply { process(interleaved) }.finishDbtp().toDouble()
    }

    private fun runLimiter(
        sampleRate: Int,
        left: FloatArray,
        right: FloatArray,
        partitions: IntArray
    ): Triple<FloatArray, FloatArray, Float> {
        val limiter = LookaheadTruePeakLimiter(
            sampleRate = sampleRate,
            channels = 2,
            ceiling = 0.8912509f,
            marginDb = 0.5f,
            lookaheadMs = 5f,
            releaseMs = 120f
        )
        val outputLeft = FloatArray(left.size + limiter.latencyFrames + 4)
        val outputRight = FloatArray(outputLeft.size)
        val scratchOutput = FloatArray(2)
        val drainOutput = FloatArray((limiter.latencyFrames + 2) * 2)
        val scratch = FloatArray(2)
        val raw = IntArray(2)
        val outRaw = IntArray(2)
        val drainRaw = IntArray(drainOutput.size)
        val bypass = BooleanArray(outputLeft.size)
        val drainBypass = BooleanArray(limiter.latencyFrames + 2)
        var written = 0
        var cursor = 0
        var minGain = 1f

        while (cursor < left.size) {
            val count = minOf(partitions[cursor % partitions.size], left.size - cursor)
            limiter.beginBlock()
            for (frame in cursor until cursor + count) {
                scratch[0] = left[frame]
                scratch[1] = right[frame]
                if (limiter.processFrame(
                        scratch, 0, raw, true, true,
                        scratchOutput, outRaw, 0, bypass, 0
                    )) {
                    outputLeft[written] = scratchOutput[0]
                    outputRight[written] = scratchOutput[1]
                    written++
                }
            }
            minGain = minOf(minGain, limiter.blockMinimumGain)
            cursor += count
        }

        limiter.beginBlock()
        val drained = limiter.drain(drainOutput, drainRaw, drainBypass)
        repeat(drained) { frame ->
            outputLeft[written] = drainOutput[frame * 2]
            outputRight[written] = drainOutput[frame * 2 + 1]
            written++
        }
        minGain = minOf(minGain, limiter.blockMinimumGain)
        assertEquals("EOS drain must flush lookahead latency", left.size, written)
        return Triple(outputLeft.copyOf(written), outputRight.copyOf(written), minGain)
    }

}
