package com.batmusic.app.audio

import androidx.media3.common.util.UnstableApi
import kotlin.math.log10

data class BatAudioTelemetry(
    val requestedGainDb: Float = 0f,
    val appliedGainDb: Float = 0f,
    val lowBandInputDbfs: Float = -120f,
    val lowBandOutputDbfs: Float = -120f,
    val lowBandGainDb: Float = 0f,
    val midBandInputDbfs: Float = -120f,
    val midBandOutputDbfs: Float = -120f,
    val midBandGainDb: Float = 0f,
    val highBandInputDbfs: Float = -120f,
    val highBandOutputDbfs: Float = -120f,
    val highBandGainDb: Float = 0f
)

data class AudioEngineMeter(
    val peak: Float,
    val limiterActive: Boolean,
    val limitedBlocks: Long,
    val limiterGainReductionDb: Float,
    val compressorGainReductionDb: Float,
    val preLimiterPeak: Float,
    val preLimiterRmsDb: Float,
    val outputRmsDb: Float,
    val momentaryLufs: Float,
    val integratedLufs: Float,
    val telemetry: BatAudioTelemetry = BatAudioTelemetry()
)
data class AudioVisualizerFrame(val waveform: FloatArray, val spectrum: FloatArray)

/** Owns the single PCM processor and exposes an immutable snapshot to the service/UI layer. */
@UnstableApi
class AudioEngine {
    val audioPathMonitor = AudioPathMonitor()
    val processor = BatAudioProcessor().also { it.audioPathMonitor = audioPathMonitor }
    @Volatile private var currentSettings = BatAudioSettings()
    @Volatile var visualizerMode: String = "OFF"
        private set
    private val visualizerSamples = FloatArray(4096)
    private val spectrumAnalyzer = BatSpectrumAnalyzer(4096)
    private val spectrumMagnitudes = FloatArray(2048)

    fun setVisualizerMode(mode: String) {
        visualizerMode = mode.takeIf { it in setOf("OFF", "SPECTRUM", "WAVEFORM") } ?: "OFF"
        processor.visualizerEnabled = visualizerMode != "OFF"
    }

    fun configure(settings: BatAudioSettings) {
        currentSettings = settings
        processor.settings = settings
    }

    fun meter() = AudioEngineMeter(
        processor.outputPeak, processor.limiterActive, processor.clippingBlocks,
        processor.limiterGainReductionDb, processor.compressorGainReductionDb,
        processor.preLimiterPeak, processor.preLimiterRmsDb, processor.outputRmsDb,
        processor.momentaryLufs, processor.integratedLufs,
        BatAudioTelemetry(
            requestedGainDb = processor.requestedGainDb,
            appliedGainDb = processor.appliedGainDb,
            lowBandInputDbfs = energyDbfs(processor.lowBandInputEnergy),
            lowBandOutputDbfs = energyDbfs(processor.lowBandOutputEnergy),
            lowBandGainDb = energyGainDb(processor.lowBandInputEnergy, processor.lowBandOutputEnergy),
            midBandInputDbfs = energyDbfs(processor.midBandInputEnergy),
            midBandOutputDbfs = energyDbfs(processor.midBandOutputEnergy),
            midBandGainDb = energyGainDb(processor.midBandInputEnergy, processor.midBandOutputEnergy),
            highBandInputDbfs = energyDbfs(processor.highBandInputEnergy),
            highBandOutputDbfs = energyDbfs(processor.highBandOutputEnergy),
            highBandGainDb = energyGainDb(processor.highBandInputEnergy, processor.highBandOutputEnergy)
        )
    )
    private fun energyDbfs(energy: Float): Float =
        if (!energy.isFinite() || energy <= 1e-12f) -120f else (10.0 * log10(energy.toDouble())).toFloat()

    private fun energyGainDb(input: Float, output: Float): Float =
        if (!input.isFinite() || input <= 1e-12f || !output.isFinite()) 0f
        else (10.0 * log10((output / input).coerceAtLeast(1e-12f).toDouble())).toFloat().coerceIn(-60f, 24f)

    fun visualizerFrame(): AudioVisualizerFrame {
        processor.copyVisualizerSamples(visualizerSamples)
        val waveform = FloatArray(128) { i -> visualizerSamples[i * 32] }
        if (visualizerMode != "SPECTRUM") return AudioVisualizerFrame(waveform, FloatArray(16))
        spectrumAnalyzer.analyze(visualizerSamples, spectrumMagnitudes)
        val spectrum = FloatArray(16) { band ->
            (spectrumMagnitudes[spectrumBins[band]] * 2f).coerceIn(0f, 1f)
        }
        return AudioVisualizerFrame(waveform, spectrum)
    }
    fun settingsSnapshot() = currentSettings

    companion object {
        private val spectrumBins = intArrayOf(3, 5, 8, 11, 16, 23, 31, 43, 60, 84, 117, 163, 227, 315, 440, 700)
    }
}
