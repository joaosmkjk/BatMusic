package com.batmusic.app.audio

import androidx.media3.common.C
import androidx.media3.common.audio.AudioProcessor
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.nio.ByteBuffer
import java.nio.ByteOrder
import kotlin.math.PI
import kotlin.math.sin

class BatAudioTelemetryTest {
    @Test
    fun requestedAndAppliedGainSnapshotMatchesGainRampAndHeadroomPlan() {
        val settings = BatAudioSettings(
            enabled = true,
            batBoost = 200,
            preGainDb = 3f,
            compressorEnabled = false,
            multibandEnabled = false
        )
        val engine = AudioEngine()
        engine.configure(settings)
        engine.processor.configure(AudioProcessor.AudioFormat(48_000, 1, C.ENCODING_PCM_FLOAT))
        engine.processor.flush()

        repeat(2) { block ->
            val input = ByteBuffer.allocateDirect(4_096 * 4).order(ByteOrder.nativeOrder())
            repeat(4_096) { frame ->
                val t = (block * 4_096 + frame).toDouble() / 48_000.0
                val sample = (
                    0.18 * sin(2.0 * PI * 80.0 * t) +
                        0.12 * sin(2.0 * PI * 997.0 * t) +
                        0.08 * sin(2.0 * PI * 8_000.0 * t)
                    ).toFloat()
                input.putFloat(sample)
            }
            input.flip()
            engine.processor.queueInput(input)
        }

        val telemetry = engine.meter().telemetry
        val plan = BatGainStaging.plan(settings)
        val requested = settings.preGainDb + 6.0206f
        val applied = plan.inputGainDb + 6.0206f

        println(
            "BAT_TELEMETRY requested_gain_db=${telemetry.requestedGainDb} " +
                "applied_gain_db=${telemetry.appliedGainDb} " +
                "low_dbfs=${telemetry.lowBandInputDbfs}->${telemetry.lowBandOutputDbfs} " +
                "mid_dbfs=${telemetry.midBandInputDbfs}->${telemetry.midBandOutputDbfs} " +
                "high_dbfs=${telemetry.highBandInputDbfs}->${telemetry.highBandOutputDbfs}"
        )

        assertEquals(requested, telemetry.requestedGainDb, 0.02f)
        assertEquals(applied, telemetry.appliedGainDb, 0.02f)
        assertTrue(telemetry.lowBandInputDbfs > -120f)
        assertTrue(telemetry.midBandInputDbfs > -120f)
        assertTrue(telemetry.highBandInputDbfs > -120f)
        assertEquals(0f, telemetry.lowBandGainDb, 0.02f)
        assertEquals(0f, telemetry.midBandGainDb, 0.02f)
        assertEquals(0f, telemetry.highBandGainDb, 0.02f)
    }

    @Test
    fun multibandTelemetryReportsPerBandReductionWhenDynamicsAreActive() {
        val settings = BatAudioSettings(
            enabled = true,
            limiterEnabled = false,
            batBoost = 100,
            compressorEnabled = false,
            multibandEnabled = true,
            multibandThresholdDb = -30f,
            multibandRatio = 4f
        )
        val engine = AudioEngine()
        engine.configure(settings)
        engine.processor.configure(AudioProcessor.AudioFormat(48_000, 1, C.ENCODING_PCM_FLOAT))
        engine.processor.flush()

        repeat(4) { block ->
            val input = ByteBuffer.allocateDirect(4_096 * 4).order(ByteOrder.nativeOrder())
            repeat(4_096) { frame ->
                val t = (block * 4_096 + frame).toDouble() / 48_000.0
                val sample = (
                    0.5 * sin(2.0 * PI * 60.0 * t) +
                        0.05 * sin(2.0 * PI * 1_000.0 * t) +
                        0.03 * sin(2.0 * PI * 8_000.0 * t)
                    ).toFloat()
                input.putFloat(sample)
            }
            input.flip()
            engine.processor.queueInput(input)
        }

        val telemetry = engine.meter().telemetry
        println(
            "BAT_MULTIBAND low_gain_db=${telemetry.lowBandGainDb} " +
                "mid_gain_db=${telemetry.midBandGainDb} high_gain_db=${telemetry.highBandGainDb}"
        )
        assertTrue("low band should show real gain reduction", telemetry.lowBandGainDb < -1f)
        assertTrue("low band output energy should be lower than input", telemetry.lowBandOutputDbfs < telemetry.lowBandInputDbfs)
        assertTrue("all band energies should be finite",
            telemetry.lowBandOutputDbfs.isFinite() &&
                telemetry.midBandOutputDbfs.isFinite() &&
                telemetry.highBandOutputDbfs.isFinite())
    }
}
