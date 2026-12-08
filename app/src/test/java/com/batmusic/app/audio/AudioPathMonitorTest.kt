package com.batmusic.app.audio

import androidx.media3.common.C
import androidx.media3.common.Format
import androidx.media3.common.MimeTypes
import androidx.media3.common.audio.AudioProcessor
import org.junit.Assert.assertEquals
import org.junit.Test

class AudioPathMonitorTest {
    @Test
    fun pcmIsNotReportedActiveUntilProcessorReceivesPcm() {
        val monitor = AudioPathMonitor()
        monitor.onInputFormatChanged(pcmFormat())
        monitor.onAudioTrackInitialized(C.ENCODING_PCM_16BIT, offload = false)

        assertEquals(AudioPathMonitor.State.UNKNOWN, monitor.state)
        monitor.markPcmProcessed(48_000, 2, C.ENCODING_PCM_16BIT)
        assertEquals(AudioPathMonitor.State.PCM_PROCESSED, monitor.state)
        monitor.markPcmProcessed(48_000, 2, C.ENCODING_PCM_16BIT)
        assertEquals(AudioPathMonitor.State.PCM_PROCESSED, monitor.state)
    }

    @Test
    fun encodedPassthroughAndOffloadAreReportedSeparately() {
        val monitor = AudioPathMonitor()
        monitor.onInputFormatChanged(encodedFormat())
        monitor.onAudioTrackInitialized(C.ENCODING_AC3, offload = false)
        assertEquals(AudioPathMonitor.State.PASSTHROUGH, monitor.state)

        monitor.onInputFormatChanged(encodedFormat())
        monitor.onAudioTrackInitialized(C.ENCODING_AAC_LC, offload = true)
        assertEquals(AudioPathMonitor.State.OFFLOAD, monitor.state)
    }

    @Test
    fun newFormatAndTrackClearPreviousProcessingEvidence() {
        val monitor = AudioPathMonitor()
        monitor.onInputFormatChanged(pcmFormat())
        monitor.onAudioTrackInitialized(C.ENCODING_PCM_16BIT, offload = false)
        monitor.markPcmProcessed(48_000, 2, C.ENCODING_PCM_16BIT)
        assertEquals(AudioPathMonitor.State.PCM_PROCESSED, monitor.state)

        monitor.onInputFormatChanged(encodedFormat())
        assertEquals(AudioPathMonitor.State.UNKNOWN, monitor.state)
        assertEquals(MimeTypes.AUDIO_AAC, monitor.inputMimeType)
        monitor.onAudioTrackInitialized(C.ENCODING_AAC_LC, offload = false)
        assertEquals(AudioPathMonitor.State.PASSTHROUGH, monitor.state)

        monitor.resetForTrack()
        assertEquals(AudioPathMonitor.State.UNKNOWN, monitor.state)
        assertEquals(null, monitor.inputMimeType)
    }

    @Test
    fun processorConfigurationAloneDoesNotConfirmProcessedAudio() {
        val monitor = AudioPathMonitor()
        monitor.onInputFormatChanged(pcmFormat())
        monitor.onProcessorConfigured(AudioProcessor.AudioFormat(48_000, 2, C.ENCODING_PCM_FLOAT))
        monitor.onAudioTrackInitialized(C.ENCODING_PCM_FLOAT, offload = false)

        assertEquals(AudioPathMonitor.State.UNKNOWN, monitor.state)
        assertEquals(C.ENCODING_PCM_FLOAT, monitor.inputEncoding)
    }

    @Test
    fun gaplessSameFormatTrackCanReconfirmPcmWithoutAnotherSinkCallback() {
        val monitor = AudioPathMonitor()
        monitor.onInputFormatChanged(pcmFormat())
        monitor.onAudioTrackInitialized(C.ENCODING_PCM_16BIT, offload = false)
        monitor.markPcmProcessed(48_000, 2, C.ENCODING_PCM_16BIT)
        assertEquals(AudioPathMonitor.State.PCM_PROCESSED, monitor.state)

        monitor.resetForTrack()
        assertEquals(AudioPathMonitor.State.UNKNOWN, monitor.state)
        monitor.markPcmProcessed(48_000, 2, C.ENCODING_PCM_16BIT)
        assertEquals(AudioPathMonitor.State.PCM_PROCESSED, monitor.state)
        assertEquals(MimeTypes.AUDIO_RAW, monitor.inputMimeType)
    }

    private fun pcmFormat() = Format.Builder()
        .setSampleMimeType(MimeTypes.AUDIO_RAW)
        .setSampleRate(48_000)
        .setChannelCount(2)
        .setPcmEncoding(C.ENCODING_PCM_16BIT)
        .build()

    private fun encodedFormat() = Format.Builder()
        .setSampleMimeType(MimeTypes.AUDIO_AAC)
        .setSampleRate(48_000)
        .setChannelCount(2)
        .build()
}
