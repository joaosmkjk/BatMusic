package com.batmusic.app.audio

import androidx.media3.common.C
import androidx.media3.common.audio.AudioProcessor
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.nio.ByteOrder
import kotlin.math.PI
import kotlin.math.sin

class MultibandDynamicsTest {
    @Test
    fun nonFiniteControlsCannotPoisonAudioOutput() {
        val dynamics = MultibandDynamics(48_000, 2).apply {
            thresholdDb = Float.NaN
            ratio = Float.POSITIVE_INFINITY
            attackMs = Float.NaN
            releaseMs = Float.NEGATIVE_INFINITY
            makeupDb = Float.NaN
            updateTimeConstants()
        }
        val pcm = FloatArray(4_800 * 2) { index ->
            (0.25 * sin(2.0 * PI * 997.0 * (index / 2) / 48_000)).toFloat()
        }
        dynamics.process(pcm, 4_800)
        assertTrue(pcm.all { it.isFinite() })
    }

    @Test
    fun lowSampleRateUsesValidCrossoverFrequencies() {
        val dynamics = MultibandDynamics(8_000, 1)
        val pcm = FloatArray(8_000) { index ->
            (0.2 * sin(2.0 * PI * 1_000.0 * index / 8_000)).toFloat()
        }
        dynamics.process(pcm, pcm.size)
        assertTrue(pcm.all { it.isFinite() })
    }

    @Test
    fun extremeFiniteControlsRemainBoundedAndFinite() {
        val dynamics = MultibandDynamics(48_000, 2).apply {
            thresholdDb = -10_000f
            ratio = 10_000f
            attackMs = 0.0001f
            releaseMs = 10_000f
            makeupDb = 100f
            updateTimeConstants()
        }
        val pcm = FloatArray(4_800 * 2) { index ->
            (0.4 * sin(2.0 * PI * 500.0 * (index / 2) / 48_000)).toFloat()
        }
        dynamics.process(pcm, 4_800)
        assertTrue(pcm.all { it.isFinite() })
    }

    @Test
    fun stereoChannelsShareLinkedGainReduction() {
        val sampleRate = 48_000
        val frames = sampleRate
        val input = FloatArray(frames * 2)
        for (frame in 0 until frames) {
            val sample = sin(2.0 * PI * 100.0 * frame / sampleRate).toFloat()
            input[frame * 2] = sample * 0.6f
            input[frame * 2 + 1] = sample * 0.15f
        }
        val original = input.copyOf()
        val dynamics = MultibandDynamics(sampleRate, 2).apply {
            thresholdDb = -30f
            ratio = 4f
            attackMs = 1f
            releaseMs = 80f
            makeupDb = 0f
            updateTimeConstants()
        }

        dynamics.process(input, frames)

        fun rms(channel: Int, samples: FloatArray): Double {
            var sum = 0.0
            var count = 0
            for (frame in 4_800 until frames) {
                val value = samples[frame * 2 + channel].toDouble()
                sum += value * value
                count++
            }
            return kotlin.math.sqrt(sum / count)
        }

        val leftGain = rms(0, input) / rms(0, original)
        val rightGain = rms(1, input) / rms(1, original)
        assertTrue("The louder channel should trigger meaningful compression", leftGain < 0.95)
        assertTrue(
            "Stereo-linked detection should apply nearly identical gain to both channels",
            kotlin.math.abs(leftGain - rightGain) < 0.01
        )
    }


    @Test
    fun multibandPathStillPassesThroughOutputTruePeakLimiter() {
        val sampleRate = 48_000
        val frames = 8_192
        val processor = BatAudioProcessor().apply {
            settings = BatAudioSettings(
                enabled = true,
                limiterEnabled = true,
                batBoost = 300,
                compressorEnabled = false,
                multibandEnabled = true,
                multibandThresholdDb = 0f,
                multibandRatio = 1f
            )
            configure(AudioProcessor.AudioFormat(sampleRate, 2, C.ENCODING_PCM_FLOAT))
            flush()
        }
        val input = java.nio.ByteBuffer.allocateDirect(frames * 2 * 4).order(ByteOrder.nativeOrder())
        for (frame in 0 until frames) {
            val sample = (0.8 * sin(2.0 * PI * 1_000.0 * frame / sampleRate)).toFloat()
            input.putFloat(sample)
            input.putFloat(sample)
        }
        input.flip()

        processor.queueInput(input)
        val live = processor.output.order(ByteOrder.nativeOrder()).asFloatBuffer()
        val liveSamples = FloatArray(live.remaining()).also(live::get)
        assertTrue("The multiband signal should exercise the output limiter", processor.limiterActive)

        processor.queueEndOfStream()
        val tail = processor.output.order(ByteOrder.nativeOrder()).asFloatBuffer()
        val tailSamples = FloatArray(tail.remaining()).also(tail::get)
        val maximumSamplePeak = (liveSamples.asSequence() + tailSamples.asSequence())
            .maxOfOrNull { kotlin.math.abs(it) } ?: 0f

        assertTrue(
            "The final limiter must keep multiband output below its internal safety target",
            maximumSamplePeak <= 0.85f
        )
    }


    @Test
    fun resetClearsFilterAndDetectorHistoryForTrackBoundary() {
        val reused = MultibandDynamics(48_000, 2).apply {
            thresholdDb = -24f
            ratio = 4f
            attackMs = 4f
            releaseMs = 240f
            makeupDb = 1.5f
            updateTimeConstants()
        }
        val fresh = MultibandDynamics(48_000, 2).apply {
            thresholdDb = -24f
            ratio = 4f
            attackMs = 4f
            releaseMs = 240f
            makeupDb = 1.5f
            updateTimeConstants()
        }
        val previousTrack = FloatArray(9_600) { index ->
            (0.92 * sin(2.0 * PI * 80.0 * (index / 2) / 48_000)).toFloat()
        }
        reused.process(previousTrack, previousTrack.size / 2)
        reused.reset()

        val nextTrackA = FloatArray(4_096) { index ->
            (0.18 * sin(2.0 * PI * 1_200.0 * (index / 2) / 48_000)).toFloat()
        }
        val nextTrackB = nextTrackA.copyOf()
        reused.process(nextTrackA, nextTrackA.size / 2)
        fresh.process(nextTrackB, nextTrackB.size / 2)

        assertArrayEquals("reset must clear prior track state", nextTrackB, nextTrackA, 0f)
        assertTrue(nextTrackA.all { it.isFinite() })
    }

    @Test
    fun repeatedResetMatchesFreshProcessorAfterPreviousTrack() {
        fun configured() = MultibandDynamics(44_100, 2).apply {
            thresholdDb = -21f
            ratio = 3.5f
            attackMs = 6f
            releaseMs = 180f
            makeupDb = 2f
            updateTimeConstants()
        }
        val reused = configured()
        val previousTrack = FloatArray(4_096) { index ->
            (0.85 * sin(2.0 * PI * 90.0 * (index / 2) / 44_100)).toFloat()
        }
        reused.process(previousTrack, previousTrack.size / 2)
        reused.reset()
        reused.reset()

        val probe = FloatArray(1_024) { index ->
            (0.3 * sin(2.0 * PI * 350.0 * (index / 2) / 44_100)).toFloat()
        }
        val expected = probe.copyOf()
        reused.process(probe, probe.size / 2)
        configured().process(expected, expected.size / 2)
        assertArrayEquals("multiple resets must isolate the next track", expected, probe, 0f)
    }

}
