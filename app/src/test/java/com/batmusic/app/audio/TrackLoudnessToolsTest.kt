package com.batmusic.app.audio

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.math.PI
import kotlin.math.sin

class TrackLoudnessToolsTest {
    @Test
    fun normalizationNeverExceedsPositiveGainOrTruePeakCeiling() {
        val plan = LoudnessNormalizer.plan(integratedLufs = -30f, truePeakDbtp = -0.5f)
        assertNotNull(plan)
        assertEquals(-1f, plan!!.appliedGainDb, 0.001f)
        assertTrue(plan.predictedTruePeakDbtp <= LoudnessNormalizer.TRUE_PEAK_CEILING_DBTP)
    }

    @Test
    fun quietTrackGetsOnlyBoundedPositiveGain() {
        val plan = LoudnessNormalizer.plan(integratedLufs = -35f, truePeakDbtp = -12f)
        assertNotNull(plan)
        assertEquals(LoudnessNormalizer.MAX_POSITIVE_GAIN_DB, plan!!.appliedGainDb, 0.001f)
        assertEquals(-32f, plan.predictedIntegratedLufs, 0.001f)
    }

    @Test
    fun silenceDoesNotReceiveNormalizationPlan() {
        assertNull(LoudnessNormalizer.plan(-120f, -120f))
    }

    @Test
    fun nonFiniteMeasurementsAreRejected() {
        assertNull(LoudnessNormalizer.plan(Float.NaN, -3f))
        assertNull(LoudnessNormalizer.plan(-20f, Float.POSITIVE_INFINITY))
    }

    @Test
    fun offlineAccumulatorProcessesBlocksWithoutRetainingPcm() {
        val rate = 48_000
        val accumulator = OfflineLoudnessAccumulator(
            mediaKey = "content://media/audio/123",
            fingerprint = "size=1234;mtime=42",
            durationMs = 2_000,
            sampleRate = rate,
            channels = 2
        )
        val block = FloatArray(4_800 * 2)
        repeat(20) { blockIndex ->
            for (frame in 0 until 4_800) {
                val sample = (0.1 * sin(2.0 * PI * 1_000.0 * (blockIndex * 4_800 + frame) / rate)).toFloat()
                block[frame * 2] = sample
                block[frame * 2 + 1] = sample
            }
            accumulator.feed(block)
        }
        val record = accumulator.finish(-2.0f)
        assertEquals("content://media/audio/123", record.mediaKey)
        assertEquals("size=1234;mtime=42", record.fingerprint)
        assertEquals(TrackLoudnessRecord.CURRENT_VERSION, record.analysisVersion)
        assertTrue(record.integratedLufs > -70f)
        assertEquals(-2f, record.truePeakDbtp, 0.001f)
    }

    @Test(expected = IllegalStateException::class)
    fun accumulatorCannotBeReusedAfterFinish() {
        val accumulator = OfflineLoudnessAccumulator("id", "fingerprint", 1_000, 48_000, 1)
        accumulator.finish(-3f)
        accumulator.feed(FloatArray(480))
    }

    @Test
    fun normalizationPolicyHandlesHighPeakAndQuietHighCrestTrack() {
        // A track with a high peak must be attenuated even when it is quieter
        // than the target; peak safety takes precedence over loudness matching.
        val highPeak = LoudnessNormalizer.plan(integratedLufs = -24f, truePeakDbtp = 0f)
        assertNotNull(highPeak)
        assertEquals(-1.5f, highPeak!!.appliedGainDb, 0.001f)
        assertEquals(-1.5f, highPeak.predictedTruePeakDbtp, 0.001f)

        // Quiet material with ample peak margin may receive only the configured
        // positive cap; the normalizer must not chase the target without bound.
        val quiet = LoudnessNormalizer.plan(integratedLufs = -42f, truePeakDbtp = -18f)
        assertNotNull(quiet)
        assertEquals(3f, quiet!!.appliedGainDb, 0.001f)
        assertEquals(-39f, quiet.predictedIntegratedLufs, 0.001f)
    }

    @Test
    fun normalizationGainNeverMovesPeakAboveCeilingAcrossBoundaryCases() {
        val cases = listOf(
            -70f to -70f,
            -35f to -10f,
            -24f to -2f,
            -18f to -0.1f,
            -12f to -20f,
            -8f to 1f
        )
        for ((lufs, peak) in cases) {
            val plan = LoudnessNormalizer.plan(lufs, peak) ?: continue
            assertTrue("gain exceeded positive cap for LUFS=$lufs", plan.appliedGainDb <= 3f + 1e-4f)
            assertTrue("predicted TP exceeds ceiling for LUFS=$lufs, TP=$peak",
                plan.predictedTruePeakDbtp <= LoudnessNormalizer.TRUE_PEAK_CEILING_DBTP + 1e-4f)
            assertTrue("gain exceeded cut cap for LUFS=$lufs", plan.appliedGainDb >= -12f - 1e-4f)
        }
    }
}
