package com.batmusic.app.audio

import androidx.media3.common.Format
import androidx.media3.exoplayer.audio.AudioSink

/** Observes actual sink input/output formats while forwarding the full AudioSink contract. */
internal class ObservedAudioSink(
    private val delegate: AudioSink,
    private val pathMonitor: AudioPathMonitor,
    private val processor: BatAudioProcessor
) : AudioSink by delegate {

    override fun configure(inputFormat: Format, specifiedBufferSize: Int, outputChannels: IntArray?) {
        pathMonitor.onInputFormatChanged(inputFormat)
        processor.resetForSinkConfiguration()
        delegate.configure(inputFormat, specifiedBufferSize, outputChannels)
    }

    override fun setListener(listener: AudioSink.Listener) {
        delegate.setListener(object : AudioSink.Listener by listener {
            override fun onAudioTrackInitialized(audioTrackConfig: AudioSink.AudioTrackConfig) {
                pathMonitor.onAudioTrackInitialized(audioTrackConfig.encoding, audioTrackConfig.offload)
                listener.onAudioTrackInitialized(audioTrackConfig)
            }
        })
    }
}
