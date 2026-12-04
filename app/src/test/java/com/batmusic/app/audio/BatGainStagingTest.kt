package com.batmusic.app.audio

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class BatGainStagingTest {
    @Test
    fun flatSettingsDoNotAddHeadroomAttenuation() {
        val plan = BatGainStaging.plan(BatAudioSettings())
        assertEquals(0f, plan.estimatedPositiveStackDb, 0.0001f)
        assertEquals(0f, plan.headroomDb, 0.0001f)
        assertEquals(0f, plan.inputGainDb, 0.0001f)
    }

    @Test
    fun budgetIncludesBoostAndPositiveCompressorMakeup() {
        val base = BatGainStaging.plan(BatAudioSettings(enabled = true))
        val boost = BatGainStaging.plan(BatAudioSettings(enabled = true, preGainDb = 2f, batBoost = 200))
        val compressor = BatGainStaging.plan(
            BatAudioSettings(enabled = true, compressorEnabled = true, compressorMakeupDb = 12f)
        )
        assertTrue(boost.estimatedPositiveStackDb > base.estimatedPositiveStackDb)
        assertTrue(compressor.estimatedPositiveStackDb > base.estimatedPositiveStackDb)
        assertTrue(boost.headroomDb > base.headroomDb)
        assertTrue(compressor.headroomDb > base.headroomDb)
    }

    @Test
    fun budgetAccountsForOverlappingPositiveEqBands() {
        val single = BatGainStaging.plan(
            BatAudioSettings(enabled = true, equalizerEnabled = true,
                bandGainsDb = listOf(6f) + List(9) { 0f }), peakFilterGainDb = 6f
        )
        val stacked = BatGainStaging.plan(
            BatAudioSettings(enabled = true, equalizerEnabled = true,
                bandGainsDb = List(10) { 6f }), peakFilterGainDb = 12f
        )
        assertTrue(stacked.estimatedPositiveStackDb > single.estimatedPositiveStackDb)
        assertTrue(stacked.estimatedPositiveStackDb <= 24f)
        assertTrue(stacked.headroomDb > single.headroomDb)
    }

    @Test
    fun disabledToneEngineDoesNotBudgetInactiveEqOrMakeup() {
        val plan = BatGainStaging.plan(
            BatAudioSettings(
                enabled = false,
                equalizerEnabled = true,
                bandGainsDb = List(10) { 12f },
                preGainDb = 12f,
                compressorEnabled = true,
                compressorMakeupDb = 12f,
                batBoost = 200
            )
        )
        assertEquals(0f, plan.estimatedPositiveStackDb, 0.0001f)
        assertEquals(0f, plan.inputGainDb, 0.0001f)
    }

    @Test
    fun maximumControlsAreIncludedInTheExpandedHeadroomBudget() {
        val plan = BatGainStaging.plan(
            BatAudioSettings(
                enabled = true,
                preGainDb = 24f,
                equalizerEnabled = true,
                bandGainsDb = List(10) { 12f },
                bassBoost = 100,
                batBoost = 300,
                compressorEnabled = true,
                compressorMakeupDb = 24f
            ), peakFilterGainDb = 36f
        )
        // The gain-budget implementation intentionally caps its summed estimate at 96 dB.
        assertEquals(96f, plan.estimatedPositiveStackDb, 0.001f)
        assertTrue(plan.headroomDb.isFinite())
        assertTrue(plan.headroomDb > 0f)
        assertTrue(plan.inputGainDb.isFinite())
    }

    @Test
    fun nonFiniteAndOutOfRangeControlsCannotPoisonBudget() {
        val plan = BatGainStaging.plan(
            BatAudioSettings(
                enabled = true,
                equalizerEnabled = true,
                bandGainsDb = listOf(Float.NaN) + List(9) { 100f },
                preGainDb = Float.POSITIVE_INFINITY,
                compressorEnabled = true,
                compressorMakeupDb = Float.NaN,
                batBoost = 999
            )
        )
        assertTrue(plan.estimatedPositiveStackDb.isFinite())
        assertTrue(plan.headroomDb.isFinite())
        assertTrue(plan.inputGainDb.isFinite())
        assertTrue(plan.headroomDb >= 0f)
        assertTrue(plan.inputGainDb <= 0f)
    }

    @Test fun exactBudgetFullyCompensatesExcessAboveSevenDb() {
        val plan = BatGainStaging.plan(BatAudioSettings(enabled = true, preGainDb = 2f, batBoost = 200, compressorEnabled = true, compressorMakeupDb = 3f), peakFilterGainDb = 4f)
        assertEquals(15.0206f, plan.estimatedPositiveStackDb, 0.002f)
        assertEquals(8.0206f, plan.headroomDb, 0.002f)
        assertEquals(-6.0206f, plan.inputGainDb, 0.002f)
    }
    @Test
    fun analyzedTrackPeakReplacesFixedSevenDbBudget() {
        val quietTrack = BatGainStaging.plan(
            BatAudioSettings(
                enabled = true,
                batBoost = 300,
                normalizationEnabled = true,
                normalizationGainDb = 6f,
                sourceTruePeakDbtp = -20f
            )
        )
        assertEquals(12.0412f, quietTrack.estimatedPositiveStackDb, 0.002f)
        assertEquals(0f, quietTrack.headroomDb, 0.001f)
        assertEquals(0f, quietTrack.inputGainDb, 0.001f)

        val peakLimitedTrack = BatGainStaging.plan(
            BatAudioSettings(
                enabled = true,
                batBoost = 300,
                normalizationEnabled = true,
                normalizationGainDb = 3f,
                abMatchGainDb = 3f,
                sourceTruePeakDbtp = -10f
            )
        )
        assertEquals(2.5f, 12.0412f - peakLimitedTrack.headroomDb, 0.002f)
        assertEquals(9.5412f, peakLimitedTrack.headroomDb, 0.002f)
        assertEquals(-9.5412f, peakLimitedTrack.inputGainDb, 0.002f)
    }

    @Test
    fun invalidOrNearSilentTrackPeakCannotUnlockUnboundedEffectGain() {
        val plan = BatGainStaging.plan(
            BatAudioSettings(
                enabled = true,
                preGainDb = 24f,
                batBoost = 300,
                compressorEnabled = true,
                compressorMakeupDb = 24f,
                sourceTruePeakDbtp = -120f
            )
        )
        assertEquals(53.0412f, plan.headroomDb, 0.003f)
        assertEquals(-29.0412f, plan.inputGainDb, 0.003f)
        assertTrue(plan.inputGainDb.isFinite())
        assertTrue(plan.headroomDb.isFinite())
    }

    @Test
    fun missingTrackPeakKeepsConservativeFallbackBudget() {
        val plan = BatGainStaging.plan(
            BatAudioSettings(enabled = true, batBoost = 300)
        )
        assertEquals(5.0412f, plan.headroomDb, 0.002f)
        assertEquals(-5.0412f, plan.inputGainDb, 0.002f)
    }

    @Test fun measuredFilterBudgetDoesNotSumNominalBandValues() {
        val plan = BatGainStaging.plan(BatAudioSettings(enabled = true, equalizerEnabled = true, bandGainsDb = List(10) { 12f }, batBoost = 100), peakFilterGainDb = 13.4f)
        assertEquals(13.4f, plan.estimatedPositiveStackDb, 0.001f)
        assertEquals(6.4f, plan.headroomDb, 0.001f)
        assertEquals(-6.4f, plan.inputGainDb, 0.001f)
    }
}
