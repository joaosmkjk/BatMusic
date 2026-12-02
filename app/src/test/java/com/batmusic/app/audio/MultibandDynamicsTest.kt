package com.batmusic.app.audio

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertTrue
import org.junit.Test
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
    fun repeatedResetMatchesFreshProcessorAfterSilence() {
        val dynamics = MultibandDynamics(44_100, 2)
        val silence = FloatArray(2_048)
        dynamics.process(silence, silence.size / 2)
        dynamics.reset()
        dynamics.reset()

        val probe = FloatArray(1_024) { index ->
            (0.3 * sin(2.0 * PI * 350.0 * (index / 2) / 44_100)).toFloat()
        }
        val expected = probe.copyOf()
        dynamics.process(probe, probe.size / 2)
        val fresh = MultibandDynamics(44_100, 2)
        fresh.process(expected, expected.size / 2)
        assertArrayEquals(expected, probe, 0f)
    }

}
