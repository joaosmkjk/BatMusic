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
    fun quietTrackGetsHeadroomBoundedPositiveGain() {
        val plan = LoudnessNormalizer.plan(integratedLufs = -35f, truePeakDbtp = -12f)
        assertNotNull(plan)
        assertEquals(6f, plan!!.appliedGainDb, 0.001f)
        assertEquals(-29f, plan.predictedIntegratedLufs, 0.001f)
        assertEquals(-6f, plan.predictedTruePeakDbtp, 0.001f)
    }

    @Test
    fun availablePeakMarginOverridesPositiveGainCap() {
        val plan = LoudnessNormalizer.plan(integratedLufs = -35f, truePeakDbtp = -4f)
        assertNotNull(plan)
        assertEquals(2.5f, plan!!.appliedGainDb, 0.001f)
        assertEquals(LoudnessNormalizer.TRUE_PEAK_CEILING_DBTP, plan.predictedTruePeakDbtp, 0.001f)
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
        val highPeak = LoudnessNormalizer.plan(integratedLufs = -24f, truePeakDbtp = 0f)
        assertNotNull(highPeak)
        assertEquals(-1.5f, highPeak!!.appliedGainDb, 0.001f)
        assertEquals(-1.5f, highPeak.predictedTruePeakDbtp, 0.001f)

        val quiet = LoudnessNormalizer.plan(integratedLufs = -42f, truePeakDbtp = -18f)
        assertNotNull(quiet)
        assertEquals(6f, quiet!!.appliedGainDb, 0.001f)
        assertEquals(-36f, quiet.predictedIntegratedLufs, 0.001f)
        assertEquals(-12f, quiet.predictedTruePeakDbtp, 0.001f)
    }

    @Test
    fun normalizationGainNeverMovesPeakAboveCeilingAcrossBoundaryCases() {
        val cases = listOf(-70f to -70f, -35f to -10f, -24f to -2f,
            -18f to -0.1f, -12f to -20f, -8f to 1f)
        for ((lufs, peak) in cases) {
            val plan = LoudnessNormalizer.plan(lufs, peak) ?: continue
            assertTrue("gain exceeded positive cap for LUFS=$lufs",
                plan.appliedGainDb <= LoudnessNormalizer.MAX_POSITIVE_GAIN_DB + 1e-4f)
            assertTrue("predicted TP exceeds ceiling for LUFS=$lufs, TP=$peak",
                plan.predictedTruePeakDbtp <= LoudnessNormalizer.TRUE_PEAK_CEILING_DBTP + 1e-4f)
            assertTrue("gain exceeded cut cap for LUFS=$lufs",
                plan.appliedGainDb >= LoudnessNormalizer.MAX_CUT_DB - 1e-4f)
        }
    }

    @Test
    fun normalizationPolicySatisfiesSafetyPropertiesAcrossDenseMeasurementGrid() {
        // Property-style sweep: every accepted plan must obey both independent
        // bounds, and the predicted values must equal the applied linear-dB shift.
        for (lufsStep in 0..64) {
            val lufs = -70f + lufsStep * 0.75f
            for (peakStep in 0..80) {
                val peak = -40f + peakStep * 0.5f
                val plan = LoudnessNormalizer.plan(lufs, peak) ?: continue
                assertTrue("gain > cap at LUFS=$lufs TP=$peak",
                    plan.appliedGainDb <= LoudnessNormalizer.MAX_POSITIVE_GAIN_DB + 1e-4f)
                assertTrue("gain < cut cap at LUFS=$lufs TP=$peak",
                    plan.appliedGainDb >= LoudnessNormalizer.MAX_CUT_DB - 1e-4f)
                assertTrue("TP ceiling violated at LUFS=$lufs TP=$peak",
                    plan.predictedTruePeakDbtp <= LoudnessNormalizer.TRUE_PEAK_CEILING_DBTP + 1e-4f)
                assertEquals(lufs + plan.appliedGainDb, plan.predictedIntegratedLufs, 1e-4f)
                assertEquals(peak + plan.appliedGainDb, plan.predictedTruePeakDbtp, 1e-4f)
            }
        }
    }

    @Test
    fun peakExactlyAtSafetyCeilingReceivesNoPeakDrivenGain() {
        val plan = LoudnessNormalizer.plan(-30f, LoudnessNormalizer.TRUE_PEAK_CEILING_DBTP)
        assertNotNull(plan)
        assertEquals(0f, plan!!.appliedGainDb, 0.001f)
        assertEquals(LoudnessNormalizer.TRUE_PEAK_CEILING_DBTP, plan.predictedTruePeakDbtp, 0.001f)
    }

    @Test
    fun customTargetIsHonoredOnlyWithinPolicyAndPeakBounds() {
        val safe = LoudnessNormalizer.plan(-30f, -15f, targetLufs = -20f)
        assertNotNull(safe)
        assertEquals(6f, safe!!.appliedGainDb, 0.001f)
        assertEquals(-24f, safe.predictedIntegratedLufs, 0.001f)

        val peakLimited = LoudnessNormalizer.plan(-30f, -3f, targetLufs = -20f)
        assertNotNull(peakLimited)
        assertEquals(1.5f, peakLimited!!.appliedGainDb, 0.001f)
        assertEquals(LoudnessNormalizer.TRUE_PEAK_CEILING_DBTP,
            peakLimited.predictedTruePeakDbtp, 0.001f)
    }
}
