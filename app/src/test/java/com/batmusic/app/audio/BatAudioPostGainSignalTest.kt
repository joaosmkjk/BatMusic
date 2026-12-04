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
    fun postGainChangesRampInsteadOfSteppingAtTrackAnalysisCompletion() {
        val sampleRate = 48_000
        val firstFrames = 3_000
        val totalFrames = 12_000
        val processor = BatAudioProcessor().apply {
            settings = BatAudioSettings(enabled = false, limiterEnabled = true)
            configure(AudioProcessor.AudioFormat(sampleRate, 1, C.ENCODING_PCM_FLOAT))
            flush()
        }
        val output = FloatArray(totalFrames)
        val block = ByteBuffer.allocateDirect(firstFrames * Float.SIZE_BYTES).order(ByteOrder.nativeOrder())
        var outputOffset = 0

        block.clear()
        repeat(firstFrames) { block.putFloat(0.1f) }
        block.flip()
        processor.queueInput(block)
        outputOffset += readOutput(processor, output, outputOffset)

        processor.settings = BatAudioSettings(
            enabled = false,
            limiterEnabled = true,
            normalizationEnabled = true,
            normalizationGainDb = 6f
        )
        var remaining = totalFrames - firstFrames
        while (remaining > 0) {
            val count = minOf(firstFrames, remaining)
            block.clear()
            repeat(count) { block.putFloat(0.1f) }
            block.flip()
            processor.queueInput(block)
            outputOffset += readOutput(processor, output, outputOffset)
            remaining -= count
        }
        processor.queueEndOfStream()
        outputOffset += readOutput(processor, output, outputOffset)

        assertEquals(totalFrames, outputOffset)
        val start = firstFrames + 300
        val middle = firstFrames + 1_200
        val settled = firstFrames + 3_000
        assertTrue("Post-gain should rise smoothly after analysis becomes available",
            output[start] < output[middle] && output[middle] < output[settled])
        assertEquals("The post-gain ramp should settle at the requested gain",
            6f, processor.postGainAppliedDb, 0.01f)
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


    @Test
    fun compressorAndPostGainPcmAreInvariantToQueueBlockPartitioning() {
        val sampleRate = 48_000
        val frames = 18_000
        val input = FloatArray(frames) { frame ->
            val time = frame.toDouble() / sampleRate
            val envelope = when {
                time < 0.08 -> 0.12
                time < 0.20 -> 0.72
                time < 0.28 -> 0.24
                else -> 0.55
            }
            (envelope * sin(2.0 * PI * 733.0 * frame / sampleRate)).toFloat()
        }
        val settings = BatAudioSettings(
            enabled = true,
            limiterEnabled = true,
            batBoost = 100,
            compressorEnabled = true,
            compressorThresholdDb = -24f,
            compressorRatio = 5f,
            compressorAttackMs = 4f,
            compressorReleaseMs = 160f,
            compressorMakeupDb = 2f,
            normalizationEnabled = true,
            normalizationGainDb = 2f,
            abMatchGainDb = 1f
        )

        val singleBlock = processStream(input, settings, intArrayOf(frames))
        val irregularBlocks = processStream(input, settings, intArrayOf(1, 37, 509, 2, 1_021, 113, 7, 2_003))

        assertEquals("Both partitionings must drain the complete stream", frames, singleBlock.size)
        assertEquals("Irregular partitioning must also drain every frame", frames, irregularBlocks.size)
        for (frame in 0 until frames) {
            assertEquals("Compressor/post-gain chain changed at frame $frame",
                singleBlock[frame], irregularBlocks[frame], 1e-6f)
        }
    }

    private fun processStream(input: FloatArray, settings: BatAudioSettings, partitions: IntArray): FloatArray {
        val processor = BatAudioProcessor().apply {
            this.settings = settings
            configure(AudioProcessor.AudioFormat(48_000, 1, C.ENCODING_PCM_FLOAT))
            flush()
        }
        val output = FloatArray(input.size)
        val block = ByteBuffer.allocateDirect(input.size * Float.SIZE_BYTES).order(ByteOrder.nativeOrder())
        var inputOffset = 0
        var outputOffset = 0
        var partitionIndex = 0
        while (inputOffset < input.size) {
            val count = minOf(partitions[partitionIndex % partitions.size], input.size - inputOffset)
            block.clear()
            repeat(count) { block.putFloat(input[inputOffset + it]) }
            block.flip()
            processor.queueInput(block)
            outputOffset += readOutput(processor, output, outputOffset)
            inputOffset += count
            partitionIndex++
        }
        processor.queueEndOfStream()
        outputOffset += readOutput(processor, output, outputOffset)
        assertEquals("Processor EOS must flush pending lookahead", input.size, outputOffset)
        return output.copyOf(outputOffset)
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
