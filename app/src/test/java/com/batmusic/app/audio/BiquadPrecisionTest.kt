package com.batmusic.app.audio

import androidx.media3.common.C
import androidx.media3.common.audio.AudioProcessor
import org.junit.Assert.assertTrue
import org.junit.Test
import java.nio.ByteBuffer
import java.nio.ByteOrder
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.sin
import kotlin.math.pow
import kotlin.math.sqrt

class BiquadPrecisionTest {
    @Test
    fun biquadPolesRemainInsideUnitCircleAcrossSupportedRatesAndControlRange() {
        val rates = intArrayOf(44_100, 48_000, 96_000)
        val frequencies = doubleArrayOf(31.0, 62.0, 125.0, 250.0, 500.0, 1_000.0, 2_000.0, 4_000.0, 8_000.0, 16_000.0)
        val gains = doubleArrayOf(-12.0, -6.0, 6.0, 12.0)

        for (rate in rates) {
            for (frequency in frequencies) {
                for (gain in gains) {
                    val peaking = BiquadDesign.peaking(frequency, gain, rate.toDouble())
                    assertTrue("unstable peaking filter rate=$rate hz=$frequency gain=$gain",
                        BiquadDesign.isStable(peaking.a1, peaking.a2))
                }
            }
            for (gain in gains) {
                val shelf = BiquadDesign.lowShelf(95.0, gain, rate.toDouble())
                assertTrue("unstable low shelf rate=$rate gain=$gain",
                    BiquadDesign.isStable(shelf.a1, shelf.a2))
            }
        }
        assertTrue(!BiquadDesign.isStable(2.0, 1.0))
    }

    @Test
    fun floatCoefficientCopiesMatchTheOriginalFloatDesign() {
        val rates = intArrayOf(44_100, 48_000, 96_000)
        for (rate in rates) {
            val hz = 1_000f
            val db = 6f
            val safeHz = hz.coerceIn(1f, rate * 0.45f)
            val a = 10.0.pow(db / 40.0).toFloat()
            val w = (2.0 * PI * safeHz / rate).toFloat()
            val alpha = kotlin.math.sin(w) / 2f
            val c = kotlin.math.cos(w)
            val a0 = 1f + alpha / a
            val expectedB0 = (1f + alpha * a) / a0
            val actual = BiquadDesign.peaking(hz.toDouble(), db.toDouble(), rate.toDouble()).float
            assertTrue(actual.b0.toRawBits() == expectedB0.toRawBits())
        }
    }

    @Test
    fun doubleDf2tTracksFloatPathAndReportsCpuCost() {
        val rate = 48_000
        val frames = rate * 2
        val input = FloatArray(frames) { frame ->
            val t = frame.toDouble() / rate
            (0.12 * sin(2.0 * PI * 73.0 * t) +
                0.08 * sin(2.0 * PI * 997.0 * t + 0.4) +
                0.04 * sin(2.0 * PI * 8_113.0 * t + 1.1)).toFloat()
        }
        val baseSettings = BatAudioSettings(
            enabled = true,
            limiterEnabled = false,
            batBoost = 100,
            equalizerEnabled = true,
            bandGainsDb = listOf(6f, 4f, 2f, -2f, 1f, 3f, -3f, 2f, 4f, -1f),
            compressorEnabled = false
        )

        val floatRun = process(baseSettings.copy(eqDoublePrecisionEnabled = false), input, rate)
        val doubleRun = process(baseSettings.copy(eqDoublePrecisionEnabled = true), input, rate)
        var maxError = 0.0
        var errorSquareSum = 0.0
        for (i in input.indices) {
            val error = abs(floatRun.samples[i] - doubleRun.samples[i]).toDouble()
            maxError = maxOf(maxError, error)
            errorSquareSum += error * error
        }
        val rmsError = sqrt(errorSquareSum / input.size)
        val floatNs = benchmark(baseSettings.copy(eqDoublePrecisionEnabled = false), rate)
        val doubleNs = benchmark(baseSettings.copy(eqDoublePrecisionEnabled = true), rate)

        println(
            "EQ_PRECISION max_abs_error=$maxError rms_error=$rmsError " +
                "float_ns_per_block=$floatNs double_ns_per_block=$doubleNs " +
                "block_frames=256 sample_rate=$rate"
        )
        assertTrue("Float/Double EQ output error must remain bounded", maxError < 3e-4)
        assertTrue("Float/Double EQ RMS error must remain bounded", rmsError < 1.5e-4)
        assertTrue(floatNs.isFinite() && floatNs > 0.0)
        assertTrue(doubleNs.isFinite() && doubleNs > 0.0)
    }

    private data class ProcessResult(val samples: FloatArray)

    private fun process(settings: BatAudioSettings, input: FloatArray, rate: Int): ProcessResult {
        val processor = configured(settings, rate)
        val result = FloatArray(input.size)
        val blockFrames = 512
        val buffer = ByteBuffer.allocateDirect(blockFrames * 4).order(ByteOrder.nativeOrder())
        var inputOffset = 0
        var outputOffset = 0

        while (inputOffset < input.size) {
            val count = minOf(blockFrames, input.size - inputOffset)
            buffer.clear()
            for (i in 0 until count) buffer.putFloat(input[inputOffset + i])
            buffer.flip()
            processor.queueInput(buffer)
            val output = processor.output.order(ByteOrder.nativeOrder()).asFloatBuffer()
            val produced = output.remaining()
            output.get(result, outputOffset, produced)
            outputOffset += produced
            inputOffset += count
        }

        processor.queueEndOfStream()
        val tail = processor.output.order(ByteOrder.nativeOrder()).asFloatBuffer()
        val tailCount = tail.remaining()
        tail.get(result, outputOffset, tailCount)
        outputOffset += tailCount
        assertTrue("EQ processor must preserve sample count", outputOffset == input.size)
        return ProcessResult(result)
    }

    private fun benchmark(settings: BatAudioSettings, rate: Int): Double {
        val processor = configured(settings, rate)
        val frames = 256
        val buffer = ByteBuffer.allocateDirect(frames * 4).order(ByteOrder.nativeOrder())
        val warmup = 300
        val iterations = 1_500
        var elapsed = 0L
        repeat(warmup + iterations) { block ->
            buffer.clear()
            repeat(frames) { frame ->
                val absolute = block * frames + frame
                buffer.putFloat(0.1f * sin(2.0 * PI * 997.0 * absolute / rate).toFloat())
            }
            buffer.flip()
            if (block >= warmup) {
                val start = System.nanoTime()
                processor.queueInput(buffer)
                elapsed += System.nanoTime() - start
            } else {
                processor.queueInput(buffer)
            }
            val output = processor.output
            output.position(output.limit())
        }
        return elapsed.toDouble() / iterations
    }

    private fun configured(settings: BatAudioSettings, rate: Int): BatAudioProcessor {
        val processor = BatAudioProcessor()
        processor.settings = settings
        processor.configure(AudioProcessor.AudioFormat(rate, 1, C.ENCODING_PCM_FLOAT))
        processor.flush()
        return processor
    }
}
