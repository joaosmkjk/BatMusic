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

class HybridCompressorTest {
    @Test
    fun hybridSidechainReducesBassDrivenGainReductionWithoutFilteringProgramAudio() {
        val sampleRate = 48_000
        val input = FloatArray(sampleRate * 2) { frame ->
            (0.7 * sin(2.0 * PI * 60.0 * frame / sampleRate)).toFloat()
        }
        val base = BatAudioSettings(
            enabled = true,
            limiterEnabled = false,
            batBoost = 100,
            compressorEnabled = true,
            compressorThresholdDb = -18f,
            compressorRatio = 2f,
            compressorAttackMs = 10f,
            compressorReleaseMs = 150f,
            compressorMakeupDb = 0f
        )
        val fullBand = process(base.copy(compressorHybridDetectorEnabled = false), input, sampleRate)
        val hybrid = process(
            base.copy(
                compressorHybridDetectorEnabled = true,
                compressorDetectorBlend = 0.5f,
                compressorSidechainHighPassHz = 120f,
                compressorKneeDb = 6f
            ),
            input,
            sampleRate
        )

        println(
            "COMPRESSOR_HYBRID full_band_gr_db=" + fullBand.gainReductionDb +
                " hybrid_gr_db=" + hybrid.gainReductionDb +
                " full_band_output_rms=" + fullBand.outputRms +
                " hybrid_output_rms=" + hybrid.outputRms
        )
        assertTrue("full-band compressor should react to the 60 Hz test tone", fullBand.gainReductionDb > 3f)
        assertTrue("high-passed hybrid sidechain should reduce bass-driven GR",
            hybrid.gainReductionDb < fullBand.gainReductionDb - 1f)
        assertTrue("hybrid sidechain must still produce measurable compression",
            hybrid.gainReductionDb > 0.5f)
        assertTrue("main signal must remain finite", hybrid.outputRms.isFinite())
    }

    @Test
    fun sidechainHighPassDoesNotFilterProgramAudio() {
        val sampleRate = 48_000
        val input = FloatArray(4_096) { frame ->
            (0.18 * sin(2.0 * PI * 60.0 * frame / sampleRate) +
                0.07 * sin(2.0 * PI * 1_000.0 * frame / sampleRate)).toFloat()
        }
        val result = process(
            BatAudioSettings(
                enabled = true,
                limiterEnabled = false,
                batBoost = 100,
                compressorEnabled = true,
                compressorThresholdDb = 0f,
                compressorRatio = 2f,
                compressorHybridDetectorEnabled = true,
                compressorSidechainHighPassHz = 120f,
                compressorDetectorBlend = 0.5f
            ),
            input,
            sampleRate
        )
        assertTrue("zero-dB threshold must not compress this low-level program",
            result.gainReductionDb < 1e-4f)
        assertTrue("the sidechain HPF must not attenuate program samples",
            result.samples.indices.all { abs(result.samples[it] - input[it]) < 1e-6f })
    }

    @Test
    fun hybridDetectorIsOptInAndMakeupDefaultsToZero() {
        val defaults = BatAudioSettings()
        assertTrue(!defaults.compressorEnabled)
        assertTrue(!defaults.compressorHybridDetectorEnabled)
        assertTrue(defaults.compressorMakeupDb == 0f)
        // Existing compressor defaults remain intact when the opt-in path is off.
        assertTrue(defaults.compressorAttackMs == 6f)
        assertTrue(defaults.compressorReleaseMs == 120f)
        assertTrue(defaults.compressorThresholdDb == -12f)
        assertTrue(defaults.compressorRatio == 3f)
        assertTrue(defaults.compressorKneeDb == 6f)
    }

    private data class Result(val gainReductionDb: Float, val outputRms: Float, val samples: FloatArray)

    private fun process(settings: BatAudioSettings, input: FloatArray, sampleRate: Int): Result {
        val processor = BatAudioProcessor()
        processor.settings = settings
        processor.configure(AudioProcessor.AudioFormat(sampleRate, 1, C.ENCODING_PCM_FLOAT))
        processor.flush()

        val blockFrames = 512
        val buffer = ByteBuffer.allocateDirect(blockFrames * 4).order(ByteOrder.nativeOrder())
        var offset = 0
        var lastRms = 0f
        val captured = ArrayList<Float>(input.size)
        while (offset < input.size) {
            val count = minOf(blockFrames, input.size - offset)
            buffer.clear()
            for (i in 0 until count) buffer.putFloat(input[offset + i])
            buffer.flip()
            processor.queueInput(buffer)
            val output = processor.output.order(ByteOrder.nativeOrder()).asFloatBuffer()
            var sum = 0.0
            var countSamples = 0
            while (output.hasRemaining()) {
                val value = output.get()
                captured.add(value)
                sum += value.toDouble() * value
                countSamples++
            }
            if (countSamples > 0) lastRms = kotlin.math.sqrt(sum / countSamples).toFloat()
            offset += count
        }
        return Result(processor.compressorGainReductionDb, lastRms, captured.toFloatArray())
    }
}
