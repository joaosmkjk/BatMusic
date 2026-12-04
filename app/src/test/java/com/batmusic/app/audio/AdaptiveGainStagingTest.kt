package com.batmusic.app.audio

import androidx.media3.common.C
import androidx.media3.common.audio.AudioProcessor
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.nio.ByteBuffer
import java.nio.ByteOrder
import kotlin.math.PI
import kotlin.math.log10
import kotlin.math.sin

class AdaptiveGainStagingTest {
    @Test
    fun adaptiveModeIsOptInAndLegacySevenDbBudgetRemainsAvailable() {
        val settings = BatAudioSettings(enabled = true, preGainDb = 12f, batBoost = 200)
        assertTrue(!settings.advancedGainStagingEnabled)

        val plan = BatGainStaging.plan(settings, 48_000)
        val stack = 12f + 6.0206f
        val expectedHeadroom = (stack - 7f) * 0.60f
        assertEquals(stack, plan.estimatedPositiveStackDb, 0.001f)
        assertEquals(expectedHeadroom, plan.headroomDb, 0.001f)
        assertEquals(12f - expectedHeadroom, plan.inputGainDb, 0.001f)
    }

    @Test
    fun adaptiveBudgetUsesCombinedEqResponseAndMeasuredTrackTruePeak() {
        val settings = BatAudioSettings(
            enabled = true,
            advancedGainStagingEnabled = true,
            equalizerEnabled = true,
            bandGainsDb = List(10) { 6f },
            preGainDb = 3f,
            batBoost = 200,
            normalizationEnabled = true,
            normalizationGainDb = 6f,
            trackTruePeakDbtp = -3f,
            transientMarginDb = 0.5f,
            uncertaintyMarginDb = 0.5f
        )

        val plan = BatGainStaging.plan(settings, 48_000)
        assertTrue(plan.maxEqResponseDb > 0f)
        assertTrue("frequency sweep must not sum nominal band gains", plan.maxEqResponseDb < 60f)
        assertTrue(plan.headroomDb > 0f)
        assertEquals(-1.5f, plan.predictedTruePeakDbtp, 0.02f)
        assertEquals(
            settings.preGainDb + plan.maxEqResponseDb + 6.0206f + 6f,
            plan.estimatedPositiveStackDb,
            0.03f
        )
    }

    @Test
    fun adaptiveBudgetFallsBackToFullScaleWhenTrackPeakIsUnknown() {
        val settings = BatAudioSettings(
            enabled = true,
            advancedGainStagingEnabled = true,
            batBoost = 200,
            transientMarginDb = 0.5f,
            uncertaintyMarginDb = 0.5f
        )
        val plan = BatGainStaging.plan(settings, 48_000)
        assertEquals(-1.5f, plan.predictedTruePeakDbtp, 0.02f)
        assertTrue(plan.headroomDb > 0f)
    }

    @Test
    fun adaptiveBudgetReducesLimiterWorkOnAHighPeakSine() {
        val measuredPeakDbtp = (20.0 * log10(0.9)).toFloat()
        val legacy = measureLimiterReduction(
            BatAudioSettings(enabled = true, batBoost = 200, compressorEnabled = false),
            measuredPeakDbtp
        )
        val adaptive = measureLimiterReduction(
            BatAudioSettings(
                enabled = true,
                advancedGainStagingEnabled = true,
                batBoost = 200,
                compressorEnabled = false,
                trackTruePeakDbtp = measuredPeakDbtp
            ),
            measuredPeakDbtp
        )
        println("ADAPTIVE_GAIN limiter_gr_legacy_db=$legacy limiter_gr_adaptive_db=$adaptive")
        assertTrue("adaptive headroom should reduce limiter activity", adaptive + 3f < legacy)
        assertTrue("adaptive signal should not need limiter gain reduction", adaptive < 0.1f)
    }

    private fun measureLimiterReduction(settings: BatAudioSettings, peakDbtp: Float): Float {
        val processor = BatAudioProcessor()
        processor.settings = settings.copy(trackTruePeakDbtp = peakDbtp)
        processor.configure(AudioProcessor.AudioFormat(48_000, 1, C.ENCODING_PCM_FLOAT))
        processor.flush()

        fun submit(samples: FloatArray) {
            val buffer = ByteBuffer.allocateDirect(samples.size * 4).order(ByteOrder.nativeOrder())
            samples.forEach(buffer::putFloat)
            buffer.flip()
            processor.queueInput(buffer)
        }

        // Prime the 20 ms gain ramp on silence so the measured tone is steady-state.
        submit(FloatArray(2_048))
        submit(FloatArray(4_096) { frame ->
            (0.9 * sin(2.0 * PI * 997.0 * frame / 48_000.0)).toFloat()
        })
        return processor.limiterGainReductionDb
    }
}
