package com.batmusic.app.audio

import androidx.media3.common.C
import androidx.media3.common.audio.AudioProcessor
import androidx.media3.common.audio.BaseAudioProcessor
import androidx.media3.common.util.UnstableApi
import java.nio.ByteBuffer
import java.nio.ByteOrder
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.exp
import kotlin.math.ln
import kotlin.math.pow
import kotlin.math.sin
import kotlin.math.roundToInt
import kotlin.math.sqrt
import kotlin.math.log10

/** Immutable, atomically swapped controls. queueInput reads one snapshot per PCM block. */
data class BatAudioSettings(
    /** Enables tone/gain processing; the safety limiter has its own bypass. */
    val enabled: Boolean = false,
    val limiterEnabled: Boolean = true,
    val batBoost: Int = 100,
    val equalizerEnabled: Boolean = false,
    val bandGainsDb: List<Float> = List(10) { 0f },
    /** Opt-in Double-coefficient/DF2T EQ; false keeps the established Float state path. */
    val eqDoublePrecisionEnabled: Boolean = false,
    val bassBoost: Int = 0,
    val preGainDb: Float = 0f,
    val compressorEnabled: Boolean = false,
    val compressorThresholdDb: Float = -12f,
    val compressorRatio: Float = 3f,
    val compressorAttackMs: Float = 6f,
    val compressorReleaseMs: Float = 120f,
    val compressorMakeupDb: Float = 0f,
    /** Opt-in hybrid detector; false retains the previous full-band peak detector. */
    val compressorHybridDetectorEnabled: Boolean = false,
    val compressorDetectorBlend: Float = 0.5f,
    val compressorSidechainHighPassHz: Float = 120f,
    val compressorKneeDb: Float = 6f,
    /** Independent release time for the output true-peak limiter. */
    val limiterReleaseMs: Float = 120f,
    val multibandEnabled: Boolean = false,
    val multibandThresholdDb: Float = -18f,
    val multibandRatio: Float = 2f,
    /** Offline LUFS normalization proposal; disabled until a track has valid cached analysis. */
    val normalizationEnabled: Boolean = false,
    val normalizationGainDb: Float = 0f,
    /** New peak-aware budget is opt-in; false preserves the legacy 7 dB path. */
    val advancedGainStagingEnabled: Boolean = false,
    val normalizationTargetLufs: Float = -16f,
    val normalizationMaxPositiveGainDb: Float = 6f,
    val normalizationMaxCutDb: Float = -12f,
    val normalizationTruePeakCeilingDbtp: Float = -1.5f,
    val transientMarginDb: Float = 0.5f,
    val uncertaintyMarginDb: Float = 0.5f,
    val trackTruePeakDbtp: Float? = null,
    /** Temporary A/B compensation only; never persisted as the user's master gain. */
    val abMatchGainDb: Float = 0f
)

/** PCM processor installed in ExoPlayer's DefaultAudioSink; it never changes system volume. */
@UnstableApi
class BatAudioProcessor : BaseAudioProcessor() {
    @Volatile var audioPathMonitor: AudioPathMonitor? = null

    @Volatile var settings = BatAudioSettings()
        set(value) {
            field = value
            truePeakLimiter?.setReleaseMs(value.limiterReleaseMs)
            if (sampleRate >= 8_000) {
                // Coefficients and the frequency-domain gain budget are prepared
                // on the settings publisher, not in the PCM block callback.
                filters = createFilters(value)
                gainStagingPlan = BatGainStaging.plan(value, sampleRate)
            }
        }
    @Volatile var pcmProcessingSupported = false
        private set
    @Volatile var outputPeak = 0f
        private set
    @Volatile var limiterActive = false
        private set
    @Volatile var clippingBlocks: Long = 0
        private set
    @Volatile var limiterGainReductionDb: Float = 0f
        private set
    @Volatile var compressorGainReductionDb: Float = 0f
        private set
    @Volatile var preLimiterPeak: Float = 0f
        private set
    @Volatile var preLimiterRmsDb: Float = -120f
        private set
    @Volatile var outputRmsDb: Float = -120f
        private set
    @Volatile var requestedGainDb: Float = 0f
        private set
    @Volatile var appliedGainDb: Float = 0f
        private set
    val lowBandInputEnergy: Float get() = multibandDynamics?.blockLowInputEnergy ?: 0f
    val lowBandOutputEnergy: Float get() = multibandDynamics?.blockLowOutputEnergy ?: 0f
    val midBandInputEnergy: Float get() = multibandDynamics?.blockMidInputEnergy ?: 0f
    val midBandOutputEnergy: Float get() = multibandDynamics?.blockMidOutputEnergy ?: 0f
    val highBandInputEnergy: Float get() = multibandDynamics?.blockHighInputEnergy ?: 0f
    val highBandOutputEnergy: Float get() = multibandDynamics?.blockHighOutputEnergy ?: 0f
    val momentaryLufs: Float get() = loudnessMeter?.momentaryLufs ?: LoudnessMeter.SILENCE_LUFS
    val integratedLufs: Float get() = loudnessMeter?.integratedLufs ?: LoudnessMeter.SILENCE_LUFS

    /** Requests a per-track reset; the audio thread applies it at the next PCM block boundary. */
    fun resetTrackLoudness() {
        trackLoudnessResetPending = true
    }
    @Volatile var visualizerEnabled: Boolean = false

    private var channels = 0
    private var sampleRate = 0
    private var formatSupported = false
    private var floatStates = emptyArray<Array<FloatBiquadState>>()
    private var doubleStates = emptyArray<Array<DoubleBiquadState>>()
    private var sampleBuffer = FloatArray(0)
    private var rawSampleBits = IntArray(0)
    private var outputSamples = FloatArray(0)
    private var outputRawBits = IntArray(0)
    private var outputBypassed = BooleanArray(0)
    private var truePeakLimiter: LookaheadTruePeakLimiter? = null
    private var loudnessMeter: LoudnessMeter? = null
    @Volatile private var trackLoudnessResetPending = false
    private var multibandDynamics: MultibandDynamics? = null
    private var multibandWasEnabled = false
    private var configuredEncoding = C.ENCODING_INVALID
    private var appliedSettings: BatAudioSettings? = null
    @Volatile private var gainStagingPlan = BatGainStagingPlan(0f, 0f, 0f)
    @Volatile private var filters = emptyArray<Pair<Int, BiquadCoefficients>>()
    private var compressorEnvelope = 0f
    private var sidechainHighPassCoefficient = 0f
    private var sidechainPreviousInput = FloatArray(0)
    private var sidechainPreviousOutput = FloatArray(0)
    private var sidechainRmsSquaredEnvelope = 0f
    private val inputGainRamp = LinearGainRamp()
    private var attackCoefficient = 0f
    private var releaseCoefficient = 0f
    private val visualizerRing = FloatArray(VISUALIZER_SIZE)
    @Volatile private var visualizerWritePosition = 0

    override fun onConfigure(inputAudioFormat: AudioProcessor.AudioFormat): AudioProcessor.AudioFormat {
        formatSupported = inputAudioFormat.encoding == C.ENCODING_PCM_16BIT ||
            inputAudioFormat.encoding == C.ENCODING_PCM_FLOAT
        pcmProcessingSupported = formatSupported
        channels = inputAudioFormat.channelCount
        sampleRate = inputAudioFormat.sampleRate
        configuredEncoding = inputAudioFormat.encoding
        audioPathMonitor?.onProcessorConfigured(inputAudioFormat)
        filters = createFilters(settings)
        gainStagingPlan = BatGainStaging.plan(settings, sampleRate)
        truePeakLimiter = if (formatSupported) {
            LookaheadTruePeakLimiter(sampleRate, channels, TRUE_PEAK_CEILING, marginDb = 0.5f, lookaheadMs = 5f, releaseMs = settings.limiterReleaseMs)
        } else null
        loudnessMeter = if (formatSupported) LoudnessMeter(sampleRate, channels) else null
        multibandDynamics = if (formatSupported) MultibandDynamics(sampleRate, channels) else null
        val initialOutputSamples = (truePeakLimiter?.latencyFrames ?: 0) * channels
        outputSamples = FloatArray(initialOutputSamples)
        outputRawBits = IntArray(initialOutputSamples)
        outputBypassed = BooleanArray(initialOutputSamples / channels.coerceAtLeast(1))
        return if (formatSupported) inputAudioFormat else AudioProcessor.AudioFormat.NOT_SET
    }

    override fun isActive(): Boolean = formatSupported

    override fun onFlush() {
        floatStates = Array(channels) { Array(11) { FloatBiquadState() } }
        doubleStates = Array(channels) { Array(11) { DoubleBiquadState() } }
        sidechainPreviousInput = FloatArray(channels)
        sidechainPreviousOutput = FloatArray(channels)
        attackCoefficient = exp(-1f / (sampleRate * 0.010f))
        releaseCoefficient = exp(-1f / (sampleRate * 0.150f))
        compressorEnvelope = 0f
        sidechainRmsSquaredEnvelope = 0f
        inputGainRamp.reset()
        compressorGainReductionDb = 0f
        limiterGainReductionDb = 0f
        preLimiterPeak = 0f
        preLimiterRmsDb = -120f
        outputRmsDb = -120f
        requestedGainDb = 0f
        appliedGainDb = 0f
        truePeakLimiter?.reset()
        loudnessMeter?.reset()
        trackLoudnessResetPending = false
        multibandDynamics?.reset()
        multibandWasEnabled = false
        appliedSettings = null
    }

    override fun onQueueEndOfStream() {
        val limiter = truePeakLimiter ?: return
        val pendingFrames = limiter.pendingFrames
        if (pendingFrames <= 0) {
            limiter.reset()
            return
        }
        val sampleCount = pendingFrames * channels
        ensureOutputCapacity(sampleCount)
        limiter.beginBlock()
        val drainedFrames = limiter.drain(outputSamples, outputRawBits, outputBypassed)
        val output = replaceOutputBuffer(drainedFrames * channels * bytesPerSample(configuredEncoding))
            .order(ByteOrder.nativeOrder())
        var peak = 0f
        var squareSum = 0.0
        var measuredSamples = 0
        for (frame in 0 until drainedFrames) {
            val sampleOffset = frame * channels
            writeOutputFrame(output, sampleOffset, outputBypassed[frame])
            for (channel in 0 until channels) {
                val value = outputSamples[sampleOffset + channel]
                if (value.isFinite()) {
                    peak = maxOf(peak, abs(value))
                    squareSum += value.toDouble() * value.toDouble()
                    measuredSamples++
                }
            }
        }
        outputRmsDb = if (measuredSamples > 0) (20.0 * log10(sqrt(squareSum / measuredSamples).coerceAtLeast(1e-12))).toFloat() else -120f
        loudnessMeter?.process(outputSamples, drainedFrames)
        // Match the live-block meter: report the measured sample peak without masking >0 dBFS.
        outputPeak = peak
        preLimiterPeak = limiter.blockPreLimiterPeak
        preLimiterRmsDb = limiter.blockPreLimiterRmsDb
        limiterActive = limiter.blockLimited
        limiterGainReductionDb = limiter.blockGainReductionDb
        if (limiterActive) clippingBlocks += 1
        if (visualizerEnabled) captureSamples(outputSamples, drainedFrames)
        output.flip()
        // Drain closes this stream. Reset the delayed timeline so the next
        // media item cannot inherit stale lookahead frames or silence padding.
        limiter.reset()
    }

    override fun queueInput(inputBuffer: ByteBuffer) {
        if (!inputBuffer.hasRemaining()) return
        if (trackLoudnessResetPending) {
            loudnessMeter?.reset()
            trackLoudnessResetPending = false
        }
        val input = inputBuffer.order(ByteOrder.nativeOrder())
        val byteCount = input.remaining()
        val config = settings
        if (!formatSupported) {
            val encoding = inputAudioFormat.encoding
            val bytesPerSample = if (encoding == C.ENCODING_PCM_FLOAT) 4 else 2
            val sampleCount = input.remaining() / bytesPerSample
            var peak = 0f
            if (encoding == C.ENCODING_PCM_FLOAT) {
                val view = input.asFloatBuffer()
                for (index in 0 until sampleCount) view.get(index).takeIf { it.isFinite() }?.let { peak = maxOf(peak, abs(it)) }
            } else if (encoding == C.ENCODING_PCM_16BIT) {
                val view = input.asShortBuffer()
                for (index in 0 until sampleCount) peak = maxOf(peak, abs(view.get(index) / 32768f))
            }
            outputPeak = peak
            limiterActive = false
            if (visualizerEnabled) captureInput(input, inputAudioFormat.encoding, sampleCount)
            val output = replaceOutputBuffer(byteCount)
            output.put(input)
            output.flip()
            return
        }

        val encoding = inputAudioFormat.encoding
        // One volatile flag update on the first PCM block confirms the configured processor
        // actually received audio. No allocation, lock, I/O or logging is performed here.
        val pathMonitor = audioPathMonitor
        if (pathMonitor?.state != AudioPathMonitor.State.PCM_PROCESSED) {
            pathMonitor?.markPcmProcessed(sampleRate, channels, encoding)
        }

        val bytesPerSample = bytesPerSample(encoding)
        val sampleCount = byteCount / bytesPerSample
        val frameCount = sampleCount / channels
        val inputStart = input.position()
        if (sampleBuffer.size < sampleCount) sampleBuffer = FloatArray(sampleCount)
        if (rawSampleBits.size < sampleCount) rawSampleBits = IntArray(sampleCount)
        ensureOutputCapacity(sampleCount)
        val samples = sampleBuffer
        if (encoding == C.ENCODING_PCM_FLOAT) {
            for (index in 0 until sampleCount) {
                val bits = input.getInt(inputStart + index * 4)
                val decoded = java.lang.Float.intBitsToFloat(bits)
                // Never allow NaN/Infinity to poison the true-peak detector,
                // RMS accumulator, or limiter gain computer. Keep the raw
                // bypass representation consistent with the sanitized PCM.
                val safeValue = if (decoded.isFinite()) decoded else 0f
                samples[index] = safeValue
                rawSampleBits[index] = java.lang.Float.floatToRawIntBits(safeValue)
            }
        } else {
            for (index in 0 until sampleCount) {
                val value = input.getShort(inputStart + index * 2)
                rawSampleBits[index] = value.toInt()
                samples[index] = value / 32768f
            }
        }
        input.position(input.limit())

        if (config.enabled) processEffects(samples, frameCount, config)
        else {
            compressorGainReductionDb = 0f
            requestedGainDb = 0f
            appliedGainDb = 0f
        }
        multibandDynamics?.let { dynamics ->
            dynamics.thresholdDb = config.multibandThresholdDb
            dynamics.ratio = config.multibandRatio
            val shouldProcessMultiband = config.multibandEnabled && config.enabled
            if (shouldProcessMultiband && !multibandWasEnabled) dynamics.reset()
            multibandWasEnabled = shouldProcessMultiband
            // Keep BAT ANALYZER band energies available even with dynamics bypassed.
            dynamics.process(samples, frameCount, applyDynamics = shouldProcessMultiband)
        }

        // Apply only bounded, analysis-derived post gain before the safety limiter.
        // This remains independent of tone processing so Original A/B can be level matched.
        val normalizationDb = if (config.normalizationEnabled) {
            val maxPositive = config.normalizationMaxPositiveGainDb.takeIf { it.isFinite() }?.coerceIn(0f, 12f) ?: 6f
            val maxCut = config.normalizationMaxCutDb.takeIf { it.isFinite() }?.coerceIn(-24f, 0f) ?: -12f
            config.normalizationGainDb.takeIf { it.isFinite() }?.coerceIn(maxCut, maxPositive) ?: 0f
        } else 0f
        val abMatchDb = config.abMatchGainDb.takeIf { it.isFinite() } ?: 0f
        // Tone/dynamics -> normalization -> final true-peak limiter.
        val postGainDb = (normalizationDb + abMatchDb).coerceIn(-12f, 6f)
        if (postGainDb != 0f) {
            val postGain = 10f.pow(postGainDb / 20f)
            for (index in 0 until frameCount * channels) samples[index] *= postGain
        }

        val limiter = truePeakLimiter ?: return
        val expectedOutputFrames = limiter.outputFramesAfterInput(frameCount)
        val output = replaceOutputBuffer(expectedOutputFrames * channels * bytesPerSample)
            .order(ByteOrder.nativeOrder())
        limiter.beginBlock()
        var writtenFrames = 0
        var outputBlockPeak = 0f
        var outputSquareSum = 0.0
        var outputSampleCount = 0
        for (frame in 0 until frameCount) {
            val sampleOffset = frame * channels
            if (limiter.processFrame(
                    samples, sampleOffset, rawSampleBits,
                    config.enabled || postGainDb != 0f || config.limiterEnabled,
                    config.limiterEnabled,
                    outputSamples, outputRawBits, writtenFrames * channels, outputBypassed, writtenFrames
                )) {
                val outputOffset = writtenFrames * channels
                writeOutputFrame(output, outputOffset, outputBypassed[writtenFrames])
                for (channel in 0 until channels) {
                    val value = outputSamples[outputOffset + channel]
                    if (value.isFinite()) {
                        outputBlockPeak = maxOf(outputBlockPeak, abs(value))
                        outputSquareSum += value.toDouble() * value.toDouble()
                        outputSampleCount++
                    }
                }
                writtenFrames++
            }
        }
        // Feed every emitted PCM block to the streaming loudness meter.
        loudnessMeter?.process(outputSamples, writtenFrames)
        outputPeak = outputBlockPeak
        outputRmsDb = if (outputSampleCount > 0) (20.0 * log10(sqrt(outputSquareSum / outputSampleCount).coerceAtLeast(1e-12))).toFloat() else -120f
        preLimiterPeak = limiter.blockPreLimiterPeak
        preLimiterRmsDb = limiter.blockPreLimiterRmsDb
        limiterActive = limiter.blockLimited
        limiterGainReductionDb = limiter.blockGainReductionDb
        if (limiterActive) clippingBlocks += 1
        if (visualizerEnabled) captureSamples(outputSamples, writtenFrames)
        output.flip()
    }

    /** Called at the sink boundary so a later encoded format cannot inherit stale PCM support. */
    fun resetForSinkConfiguration() {
        formatSupported = false
        pcmProcessingSupported = false
    }

    private fun processEffects(samples: FloatArray, frameCount: Int, config: BatAudioSettings) {
        if (config != appliedSettings) {
            val previous = appliedSettings
            val attackMs = config.compressorAttackMs.takeIf { it.isFinite() }?.coerceIn(1f, 100f) ?: 6f
            val releaseMs = config.compressorReleaseMs.takeIf { it.isFinite() }?.coerceIn(10f, 1_000f) ?: 120f
            attackCoefficient = exp(-1f / (sampleRate * attackMs / 1000f))
            releaseCoefficient = exp(-1f / (sampleRate * releaseMs / 1000f))
            val highPassHz = config.compressorSidechainHighPassHz
                .takeIf { it.isFinite() }?.coerceIn(20f, 500f) ?: 120f
            val rc = 1f / (2f * PI.toFloat() * highPassHz)
            val dt = 1f / sampleRate
            sidechainHighPassCoefficient = rc / (rc + dt)
            if (previous?.compressorHybridDetectorEnabled != config.compressorHybridDetectorEnabled ||
                previous?.compressorSidechainHighPassHz != config.compressorSidechainHighPassHz) {
                sidechainPreviousInput.fill(0f)
                sidechainPreviousOutput.fill(0f)
                sidechainRmsSquaredEnvelope = 0f
            }
            appliedSettings = config
        }
        val amount = ((config.batBoost.coerceIn(100, 200) - 100) / 100f)
        // Budget every positive stage before the output limiter, including the
        // BATBOOST and compressor makeup stages that are applied later in this loop.
        val inputGain = 10f.pow(gainStagingPlan.inputGainDb / 20f)
        inputGainRamp.setTarget(inputGain, (sampleRate * GAIN_RAMP_MS / 1_000f).toInt().coerceAtLeast(1))
        val extraMakeupDb = if (config.compressorEnabled) {
            config.compressorMakeupDb.takeIf { it.isFinite() }?.coerceIn(-12f, 12f) ?: 0f
        } else 0f
        val maxNormalizationGain = config.normalizationMaxPositiveGainDb.takeIf { it.isFinite() }?.coerceIn(0f, 12f) ?: 6f
        val minNormalizationGain = config.normalizationMaxCutDb.takeIf { it.isFinite() }?.coerceIn(-24f, 0f) ?: -12f
        val normalizationDb = if (config.normalizationEnabled) {
            config.normalizationGainDb.takeIf { it.isFinite() }?.coerceIn(minNormalizationGain, maxNormalizationGain) ?: 0f
        } else 0f
        val batGainLinear = 10f.pow(amount * 6.0206f / 20f)
        val compressorMakeupGain = 10f.pow(extraMakeupDb / 20f)
        // Preserve the exact legacy combined multiplier unless the opt-in hybrid
        // detector is selected; in hybrid mode the two gain stages stay separate.
        val makeupGain = if (config.compressorHybridDetectorEnabled) {
            batGainLinear * compressorMakeupGain
        } else {
            10f.pow((amount * 6.0206f + extraMakeupDb) / 20f)
        }
        val thresholdDb = config.compressorThresholdDb.takeIf { it.isFinite() }?.coerceIn(-36f, 0f) ?: -12f
        val threshold = 10f.pow(thresholdDb / 20f)
        val ratio = config.compressorRatio.takeIf { it.isFinite() }?.coerceIn(1f, 12f) ?: 3f
        val detectorBlend = config.compressorDetectorBlend.takeIf { it.isFinite() }?.coerceIn(0f, 1f) ?: 0.5f
        val kneeDb = if (config.compressorHybridDetectorEnabled) {
            config.compressorKneeDb.takeIf { it.isFinite() }?.coerceIn(0f, 18f) ?: 6f
        } else 6f
        var maximumReductionDb = 0f
        var inputGainSum = 0.0
        val activeFilters = filters

        for (frame in 0 until frameCount) {
            val offset = frame * channels
            val frameInputGain = inputGainRamp.next()
            inputGainSum += frameInputGain.toDouble()
            var framePeak = 0f
            var sidechainPeak = 0f
            var sidechainSquareSum = 0.0
            for (channel in 0 until channels) {
                val sampleIndex = offset + channel
                var value = samples[sampleIndex].let { if (it.isFinite()) it else 0f }
                for ((filterIndex, coefficients) in activeFilters) {
                    value = if (config.eqDoublePrecisionEnabled) {
                        doubleStates[channel][filterIndex].process(value.toDouble(), coefficients).toFloat()
                    } else {
                        floatStates[channel][filterIndex].process(value, coefficients)
                    }
                }
                if (!value.isFinite()) value = 0f
                value *= frameInputGain
                samples[sampleIndex] = value
                framePeak = maxOf(framePeak, abs(value))
                if (config.compressorEnabled && config.compressorHybridDetectorEnabled) {
                    val sidechainValue = sidechainHighPassCoefficient *
                        (sidechainPreviousOutput[channel] + value - sidechainPreviousInput[channel])
                    sidechainPreviousInput[channel] = value
                    sidechainPreviousOutput[channel] = sidechainValue
                    sidechainPeak = maxOf(sidechainPeak, abs(sidechainValue))
                    sidechainSquareSum += sidechainValue.toDouble() * sidechainValue
                }
            }

            // RMS is a smoothed temporal mean-square envelope, not a single-frame
            // channel RMS (which collapses to abs(sample) for mono). Only the
            // sidechain is filtered; program samples remain untouched by the HPF.
            val detectorLevel = if (config.compressorHybridDetectorEnabled) {
                val frameMeanSquare = (sidechainSquareSum / channels.coerceAtLeast(1)).toFloat()
                val rmsCoefficient = if (frameMeanSquare > sidechainRmsSquaredEnvelope) attackCoefficient else releaseCoefficient
                sidechainRmsSquaredEnvelope = rmsCoefficient * sidechainRmsSquaredEnvelope +
                    (1f - rmsCoefficient) * frameMeanSquare
                val rms = sqrt(sidechainRmsSquaredEnvelope.coerceAtLeast(0f))
                detectorBlend * sidechainPeak + (1f - detectorBlend) * rms
            } else framePeak

            // Skip detector/log/ratio work entirely when compression is disabled.
            val compressionGain = if (config.compressorEnabled) {
                val coefficient = if (detectorLevel > compressorEnvelope) attackCoefficient else releaseCoefficient
                compressorEnvelope = coefficient * compressorEnvelope + (1f - coefficient) * detectorLevel
                val detectorDb = 8.68589f * ln(compressorEnvelope.coerceAtLeast(1e-5f))
                val thresholdDb = 8.68589f * ln(threshold)
                val overThresholdDb = detectorDb - thresholdDb
                val reductionDb = when {
                    overThresholdDb <= -kneeDb / 2f -> 0f
                    overThresholdDb >= kneeDb / 2f -> overThresholdDb * (1f - 1f / ratio)
                    else -> ((overThresholdDb + kneeDb / 2f).pow(2) / (2f * kneeDb)) * (1f - 1f / ratio)
                }
                if (reductionDb > maximumReductionDb) maximumReductionDb = reductionDb
                10f.pow(-reductionDb / 20f)
            } else {
                compressorEnvelope = 0f
                1f
            }
            for (channel in 0 until channels) {
                val sampleIndex = offset + channel
                samples[sampleIndex] *= compressionGain * makeupGain
            }
        }
        compressorGainReductionDb = maximumReductionDb
        val safePreGainDb = config.preGainDb.takeIf { it.isFinite() }?.coerceIn(0f, 24f) ?: 0f
        val boostDb = amount * 6.0206f
        requestedGainDb = safePreGainDb + boostDb + extraMakeupDb + normalizationDb
        val averageInputGain = if (frameCount > 0) (inputGainSum / frameCount).toFloat() else inputGainRamp.currentGain
        appliedGainDb = 20f * log10(averageInputGain.coerceAtLeast(1e-6f)) + boostDb + extraMakeupDb + normalizationDb
    }

    private fun ensureOutputCapacity(sampleCount: Int) {
        if (outputSamples.size < sampleCount) {
            outputSamples = FloatArray(sampleCount)
            outputRawBits = IntArray(sampleCount)
            outputBypassed = BooleanArray(sampleCount / channels.coerceAtLeast(1))
        }
    }

    private fun writeOutputFrame(output: ByteBuffer, sampleOffset: Int, bypassed: Boolean) {
        for (channel in 0 until channels) {
            val index = sampleOffset + channel
            if (bypassed) {
                if (configuredEncoding == C.ENCODING_PCM_FLOAT) output.putInt(outputRawBits[index])
                else output.putShort(outputRawBits[index].toShort())
            } else if (configuredEncoding == C.ENCODING_PCM_FLOAT) {
                output.putFloat(outputSamples[index])
            } else {
                output.putShort((outputSamples[index].coerceIn(-1f, 1f) * 32768f).roundToInt().coerceIn(-32768, 32767).toShort())
            }
        }
    }

    private fun bytesPerSample(encoding: Int): Int = if (encoding == C.ENCODING_PCM_FLOAT) 4 else 2

    private fun captureInput(input: ByteBuffer, encoding: Int, sampleCount: Int) {
        if (channels <= 0) return
        val frames = sampleCount / channels
        val step = 1
        var write = visualizerWritePosition
        val inputStart = input.position()
        if (encoding == C.ENCODING_PCM_FLOAT) {
            var frame = 0
            while (frame < frames) {
                var mono = 0f
                for (channel in 0 until channels) mono += input.getFloat(inputStart + (frame * channels + channel) * 4)
                visualizerRing[write] = (mono / channels).coerceIn(-1f, 1f)
                write = (write + 1) % visualizerRing.size
                frame += step
            }
        } else if (encoding == C.ENCODING_PCM_16BIT) {
            var frame = 0
            while (frame < frames) {
                var mono = 0f
                for (channel in 0 until channels) mono += input.getShort(inputStart + (frame * channels + channel) * 2) / 32768f
                visualizerRing[write] = (mono / channels).coerceIn(-1f, 1f)
                write = (write + 1) % visualizerRing.size
                frame += step
            }
        }
        visualizerWritePosition = write
    }

    private fun captureSamples(values: FloatArray, frames: Int) {
        if (channels <= 0) return
        val step = 1
        var write = visualizerWritePosition
        var frame = 0
        while (frame < frames) {
            var mono = 0f
            val offset = frame * channels
            for (channel in 0 until channels) mono += values[offset + channel]
            visualizerRing[write] = (mono / channels).coerceIn(-1f, 1f)
            write = (write + 1) % visualizerRing.size
            frame += step
        }
        visualizerWritePosition = write
    }

    fun copyVisualizerSamples(destination: FloatArray) {
        val size = minOf(destination.size, visualizerRing.size)
        val start = visualizerWritePosition
        for (i in 0 until size) destination[i] = visualizerRing[(start + i) % visualizerRing.size]
    }

    private fun createFilters(config: BatAudioSettings): Array<Pair<Int, BiquadCoefficients>> = buildList {
        val bass = config.bassBoost.coerceIn(0, 100) * 0.12
        if (bass > 0.01) add(0 to BiquadDesign.lowShelf(95.0, bass, sampleRate.toDouble()))
        if (config.equalizerEnabled) {
            for (band in BAND_HZ.indices) {
                val gain = config.bandGainsDb.getOrElse(band) { 0f }
                    .takeIf { it.isFinite() }?.coerceIn(-12f, 12f) ?: 0f
                if (abs(gain) > 0.01f) {
                    add((band + 1) to BiquadDesign.peaking(BAND_HZ[band].toDouble(), gain.toDouble(), sampleRate.toDouble()))
                }
            }
        }
    }.toTypedArray()

    private class FloatBiquadState {
        private var x1 = 0f; private var x2 = 0f; private var y1 = 0f; private var y2 = 0f
        fun process(x: Float, c: BiquadCoefficients): Float {
            val f = c.float
            val y = f.b0 * x + f.b1 * x1 + f.b2 * x2 - f.a1 * y1 - f.a2 * y2
            x2 = x1; x1 = x; y2 = y1; y1 = y
            return y
        }
    }

    /** Direct Form II Transposed with Double state and Double coefficients. */
    private class DoubleBiquadState {
        private var z1 = 0.0
        private var z2 = 0.0
        fun process(x: Double, c: BiquadCoefficients): Double {
            val y = c.b0 * x + z1
            z1 = c.b1 * x - c.a1 * y + z2
            z2 = c.b2 * x - c.a2 * y
            return y
        }
    }

    companion object {
        private const val VISUALIZER_SIZE = 4096
        private const val GAIN_RAMP_MS = 20f
        private const val TRUE_PEAK_CEILING = 0.8912509f // -1 dBFS true-peak target
        private val BAND_HZ = floatArrayOf(31f, 62f, 125f, 250f, 500f, 1_000f, 2_000f, 4_000f, 8_000f, 16_000f)
    }
}
