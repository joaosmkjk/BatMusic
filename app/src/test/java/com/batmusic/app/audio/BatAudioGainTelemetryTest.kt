package com.batmusic.app.audio

import androidx.media3.common.C
import androidx.media3.common.audio.AudioProcessor
import org.junit.Assert.assertEquals
import org.junit.Test
import java.nio.ByteBuffer
import java.nio.ByteOrder

class BatAudioGainTelemetryTest {
    private fun configuredProcessor(settings: BatAudioSettings): BatAudioProcessor {
        val processor = BatAudioProcessor()
        processor.settings = settings
        processor.configure(AudioProcessor.AudioFormat(48_000, 2, C.ENCODING_PCM_FLOAT))
        processor.flush()
        return processor
    }

    private fun processQuietBlock(processor: BatAudioProcessor) {
        val input = ByteBuffer.allocateDirect(64 * 2 * Float.SIZE_BYTES)
            .order(ByteOrder.nativeOrder())
        repeat(64 * 2) { input.putFloat(0f) }
        input.flip()
        processor.queueInput(input)
    }

    @Test
    fun reportsRequestedNormalizationAndAbGainSeparatelyFromBudgetedGain() {
        val processor = configuredProcessor(
            BatAudioSettings(
                normalizationEnabled = true,
                normalizationGainDb = 4f,
                abMatchGainDb = 5f
            )
        )

        processQuietBlock(processor)

        assertEquals(4f, processor.normalizationRequestedGainDb, 0.0001f)
        assertEquals(5f, processor.abMatchRequestedGainDb, 0.0001f)
        // Existing combined post-gain budget is unchanged: maximum +6 dB.
        assertEquals(6f, processor.postGainAppliedDb, 0.0001f)
    }

    @Test
    fun disabledOrNonFiniteRequestsAreReportedAsZeroAndFlushClearsTelemetry() {
        val processor = configuredProcessor(
            BatAudioSettings(
                normalizationEnabled = false,
                normalizationGainDb = 8f,
                abMatchGainDb = Float.NaN
            )
        )

        processQuietBlock(processor)
        assertEquals(0f, processor.normalizationRequestedGainDb, 0.0001f)
        assertEquals(0f, processor.abMatchRequestedGainDb, 0.0001f)
        assertEquals(0f, processor.postGainAppliedDb, 0.0001f)

        processor.flush()
        assertEquals(0f, processor.normalizationRequestedGainDb, 0.0001f)
        assertEquals(0f, processor.abMatchRequestedGainDb, 0.0001f)
        assertEquals(0f, processor.postGainAppliedDb, 0.0001f)
    }

    @Test
    fun appliesAbMatchWhenNormalizationIsDisabledAndClampsNegativeCombinedGain() {
        val processor = configuredProcessor(
            BatAudioSettings(
                normalizationEnabled = false,
                normalizationGainDb = 9f,
                abMatchGainDb = -20f
            )
        )

        processQuietBlock(processor)

        assertEquals(0f, processor.normalizationRequestedGainDb, 0.0001f)
        assertEquals(-20f, processor.abMatchRequestedGainDb, 0.0001f)
        // The combined gain remains inside the established -12 dB safety budget.
        assertEquals(-12f, processor.postGainAppliedDb, 0.0001f)
    }

    @Test
    fun telemetryTracksActualCombinedGainWhenRequestsCancelEachOther() {
        val processor = configuredProcessor(
            BatAudioSettings(
                normalizationEnabled = true,
                normalizationGainDb = 5f,
                abMatchGainDb = -5f
            )
        )

        processQuietBlock(processor)

        assertEquals(5f, processor.normalizationRequestedGainDb, 0.0001f)
        assertEquals(-5f, processor.abMatchRequestedGainDb, 0.0001f)
        assertEquals(0f, processor.postGainAppliedDb, 0.0001f)
    }
}
