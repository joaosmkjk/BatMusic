package com.batmusic.app.audio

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
    fun telemetryOnlyPassPublishesAllThreeBandsWithoutChangingSignal() {
        val dynamics = MultibandDynamics(48_000, 1)
        val pcm = FloatArray(48_000) { index ->
            (0.18 * sin(2.0 * PI * 80.0 * index / 48_000) +
                0.12 * sin(2.0 * PI * 1_000.0 * index / 48_000) +
                0.08 * sin(2.0 * PI * 8_000.0 * index / 48_000)).toFloat()
        }
        val original = pcm.copyOf()
        dynamics.process(pcm, pcm.size, applyDynamics = false)

        assertTrue(pcm.contentEquals(original))
        assertTrue(dynamics.blockLowInputEnergy > 0f)
        assertTrue(dynamics.blockMidInputEnergy > 0f)
        assertTrue(dynamics.blockHighInputEnergy > 0f)
        assertTrue(kotlin.math.abs(dynamics.blockLowOutputEnergy - dynamics.blockLowInputEnergy) < 1e-7f)
        assertTrue(kotlin.math.abs(dynamics.blockMidOutputEnergy - dynamics.blockMidInputEnergy) < 1e-7f)
        assertTrue(kotlin.math.abs(dynamics.blockHighOutputEnergy - dynamics.blockHighInputEnergy) < 1e-7f)
    }

    @Test
    fun enabledDynamicsPublishesActualLowBandEnergyReduction() {
        val dynamics = MultibandDynamics(48_000, 1).apply {
            thresholdDb = -30f
            ratio = 4f
            attackMs = 1f
            releaseMs = 100f
            updateTimeConstants()
        }
        val pcm = FloatArray(24_000) { index ->
            (0.8 * sin(2.0 * PI * 80.0 * index / 48_000)).toFloat()
        }
        dynamics.process(pcm, pcm.size, applyDynamics = true)

        assertTrue(dynamics.blockLowInputEnergy > 0f)
        assertTrue(dynamics.blockLowOutputEnergy < dynamics.blockLowInputEnergy)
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
}
