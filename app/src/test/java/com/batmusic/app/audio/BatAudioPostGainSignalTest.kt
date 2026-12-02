package com.batmusic.app.audio

import androidx.media3.common.C
import androidx.media3.common.audio.AudioProcessor
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.nio.ByteBuffer
import java.nio.ByteOrder
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.log10
import kotlin.math.sin
import kotlin.math.sqrt

/** Signal-level contract tests: telemetry must agree with gain actually applied to PCM. */
class BatAudioPostGainSignalTest {
    @Test
    fun appliedPostGainMatchesMeasuredRmsWhenLimiterIsDisabled() {
        val sampleRate = 48_000
        val frames = 12_000
        val input = FloatArray(frames) { frame ->
            0.1f * sin(2.0 * PI * 1_000.0 * frame / sampleRate).toFloat()
        }
        val processor = BatAudioProcessor().apply {
            settings = BatAudioSettings(
                enabled = false,
                limiterEnabled = false,
                normalizationEnabled = true,
                normalizationGainDb = 3f,
                abMatchGainDb = 2f
            )
            configure(AudioProcessor.AudioFormat(sampleRate, 1, C.ENCODING_PCM_FLOAT))
            flush()
        }

        val output = FloatArray(frames)
        val inputBlock = ByteBuffer.allocateDirect(512 * Float.SIZE_BYTES).order(ByteOrder.nativeOrder())
        var inputOffset = 0
        var outputOffset = 0
        while (inputOffset < frames) {
            val count = minOf(512, frames - inputOffset)
            inputBlock.clear()
            repeat(count) { inputBlock.putFloat(input[inputOffset + it]) }
            inputBlock.flip()
            processor.queueInput(inputBlock)
            outputOffset += readOutput(processor, output, outputOffset)
            inputOffset += count
        }
        processor.queueEndOfStream()
        outputOffset += readOutput(processor, output, outputOffset)

        assertEquals("All delayed samples must be emitted at EOS", frames, outputOffset)
        assertEquals(3f, processor.normalizationRequestedGainDb, 0.0001f)
        assertEquals(2f, processor.abMatchRequestedGainDb, 0.0001f)
        assertEquals(5f, processor.postGainAppliedDb, 0.0001f)

        // Ignore the limiter's startup/drain padding and compare steady-state RMS.
        val start = 1_024
        val inputRms = rms(input, start)
        val outputRms = rms(output, start)
        val measuredGainDb = 20.0 * log10(outputRms / inputRms)
        assertEquals("Measured PCM gain should match effective post-gain", 5.0, measuredGainDb, 0.03)
        assertTrue("Low-level test signal should remain unclipped", output.maxOf { abs(it) } < 0.2f)
    }


    @Test
    fun compressorPostGainAndSafetyLimiterRemainConsistentTogether() {
        val sampleRate = 48_000
        val frames = 16_000
        val input = FloatArray(frames) { frame ->
            (0.65 * sin(2.0 * PI * 997.0 * frame / sampleRate)).toFloat()
        }
        val processor = BatAudioProcessor().apply {
            settings = BatAudioSettings(
                enabled = true,
                limiterEnabled = true,
                batBoost = 100,
                compressorEnabled = true,
                compressorThresholdDb = -20f,
                compressorRatio = 4f,
                compressorAttackMs = 3f,
                compressorReleaseMs = 100f,
                compressorMakeupDb = 3f,
                normalizationEnabled = true,
                normalizationGainDb = 4f,
                abMatchGainDb = 3f
            )
            configure(AudioProcessor.AudioFormat(sampleRate, 1, C.ENCODING_PCM_FLOAT))
            flush()
        }

        val output = FloatArray(frames)
        val inputBlock = ByteBuffer.allocateDirect(512 * Float.SIZE_BYTES).order(ByteOrder.nativeOrder())
        var inputOffset = 0
        var outputOffset = 0
        var limiterWasActive = false
        while (inputOffset < frames) {
            val count = minOf(512, frames - inputOffset)
            inputBlock.clear()
            repeat(count) { inputBlock.putFloat(input[inputOffset + it]) }
            inputBlock.flip()
            processor.queueInput(inputBlock)
            outputOffset += readOutput(processor, output, outputOffset)
            limiterWasActive = limiterWasActive || processor.limiterActive
            inputOffset += count
        }
        processor.queueEndOfStream()
        outputOffset += readOutput(processor, output, outputOffset)
        limiterWasActive = limiterWasActive || processor.limiterActive

        assertEquals("The stream must drain all real frames", frames, outputOffset)
        assertEquals("Combined normalization and A/B gain must obey the +6 dB budget",
            6f, processor.postGainAppliedDb, 0.0001f)
        assertTrue("Compressor should report gain reduction on the sustained hot signal",
            processor.compressorGainReductionDb > 0.5f)
        assertTrue("Safety limiter should engage after compressor and post gain", limiterWasActive)
        assertTrue("Output samples must stay under the configured -1 dBFS ceiling",
            output.maxOf { abs(it) } <= 0.8912509f)
    }

    private fun readOutput(processor: BatAudioProcessor, destination: FloatArray, offset: Int): Int {
        val output = processor.output.order(ByteOrder.nativeOrder()).asFloatBuffer()
        val count = output.remaining()
        output.get(destination, offset, count)
        return count
    }

    private fun rms(values: FloatArray, start: Int): Double {
        var sum = 0.0
        for (index in start until values.size) sum += values[index].toDouble() * values[index]
        return sqrt(sum / (values.size - start))
    }
}
