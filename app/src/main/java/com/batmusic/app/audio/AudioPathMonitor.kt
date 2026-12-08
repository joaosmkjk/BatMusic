package com.batmusic.app.audio

import androidx.media3.common.Format
import androidx.media3.common.MimeTypes
import androidx.media3.common.audio.AudioProcessor
import androidx.media3.common.util.Util

/**
 * Lightweight playback-path state shared by the service, sink observer and PCM processor.
 * Updates happen at format/track boundaries, except for a one-time flag on the first PCM block.
 */
class AudioPathMonitor {
    enum class State {
        UNKNOWN,
        PCM_PROCESSED,
        PASSTHROUGH,
        OFFLOAD
    }

    private enum class SinkOutput {
        UNKNOWN,
        PCM,
        ENCODED_PASSTHROUGH,
        ENCODED_OFFLOAD
    }

    @Volatile private var sinkOutput = SinkOutput.UNKNOWN
    @Volatile private var pcmBlockSeen = false

    @Volatile var inputMimeType: String? = null
        private set
    @Volatile var inputSampleRate: Int = Format.NO_VALUE
        private set
    @Volatile var inputChannelCount: Int = Format.NO_VALUE
        private set
    @Volatile var inputEncoding: Int = Format.NO_VALUE
        private set
    @Volatile var outputEncoding: Int = Format.NO_VALUE
        private set

    val state: State
        get() = when (sinkOutput) {
            SinkOutput.PCM -> if (pcmBlockSeen) State.PCM_PROCESSED else State.UNKNOWN
            SinkOutput.ENCODED_PASSTHROUGH -> State.PASSTHROUGH
            SinkOutput.ENCODED_OFFLOAD -> State.OFFLOAD
            SinkOutput.UNKNOWN -> if (pcmBlockSeen && Util.isEncodingLinearPcm(inputEncoding)) {
                State.PCM_PROCESSED
            } else State.UNKNOWN
        }

    /** Called by the sink wrapper before each sink format configuration. */
    fun onInputFormatChanged(format: Format) {
        inputMimeType = format.sampleMimeType
        inputSampleRate = format.sampleRate
        inputChannelCount = format.channelCount
        inputEncoding = format.pcmEncoding
        outputEncoding = Format.NO_VALUE
        pcmBlockSeen = false
        sinkOutput = SinkOutput.UNKNOWN
    }

    /** Records the PCM format accepted by the actual BatAudioProcessor instance. */
    fun onProcessorConfigured(format: AudioProcessor.AudioFormat) {
        inputMimeType = MimeTypes.AUDIO_RAW
        inputSampleRate = format.sampleRate
        inputChannelCount = format.channelCount
        inputEncoding = format.encoding
    }

    /** Called by AudioSink.Listener after the output AudioTrack is initialized. */
    fun onAudioTrackInitialized(encoding: Int, offload: Boolean) {
        outputEncoding = encoding
        sinkOutput = when {
            offload -> SinkOutput.ENCODED_OFFLOAD
            Util.isEncodingLinearPcm(encoding) -> SinkOutput.PCM
            else -> SinkOutput.ENCODED_PASSTHROUGH
        }
    }

    /** No allocation, lock, I/O or logging. Called only until the first processed PCM block. */
    fun markPcmProcessed(sampleRate: Int, channelCount: Int, encoding: Int) {
        if (!pcmBlockSeen) {
            inputMimeType = MimeTypes.AUDIO_RAW
            inputSampleRate = sampleRate
            inputChannelCount = channelCount
            inputEncoding = encoding
            pcmBlockSeen = true
        }
    }

    /** Invalidate state at media-item boundaries; a same-format gapless stream will reconfirm on PCM. */
    fun resetForTrack() {
        sinkOutput = SinkOutput.UNKNOWN
        pcmBlockSeen = false
        inputMimeType = null
        inputSampleRate = Format.NO_VALUE
        inputChannelCount = Format.NO_VALUE
        inputEncoding = Format.NO_VALUE
        outputEncoding = Format.NO_VALUE
    }
}
