package com.batmusic.app.audio

import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.pow
import kotlin.math.sin
import kotlin.math.sqrt

/** Float copies retain the exact pre-Double coefficient path for default A/B compatibility. */
internal data class FloatBiquadCoefficients(
    val b0: Float, val b1: Float, val b2: Float, val a1: Float, val a2: Float
)

internal data class BiquadCoefficients(
    val b0: Double,
    val b1: Double,
    val b2: Double,
    val a1: Double,
    val a2: Double,
    val float: FloatBiquadCoefficients
)

internal object BiquadDesign {
    fun peaking(frequencyHz: Double, gainDb: Double, sampleRate: Double): BiquadCoefficients {
        require(sampleRate >= 8_000.0)
        val hz = frequencyHz.coerceIn(1.0, sampleRate * 0.45)
        val amplitude = 10.0.pow(gainDb / 40.0)
        val omega = 2.0 * PI * hz / sampleRate
        val alpha = sin(omega) / 2.0
        val cosine = cos(omega)
        val a0 = 1.0 + alpha / amplitude
        val float = legacyPeaking(
            frequencyHz.toFloat(), gainDb.toFloat(), sampleRate.toInt()
        )
        return normalized(
            1.0 + alpha * amplitude, -2.0 * cosine, 1.0 - alpha * amplitude,
            a0, -2.0 * cosine, 1.0 - alpha / amplitude, float
        )
    }

    fun lowShelf(frequencyHz: Double, gainDb: Double, sampleRate: Double): BiquadCoefficients {
        require(sampleRate >= 8_000.0)
        val hz = frequencyHz.coerceIn(1.0, sampleRate * 0.45)
        val amplitude = 10.0.pow(gainDb / 40.0)
        val omega = 2.0 * PI * hz / sampleRate
        val cosine = cos(omega)
        val alpha = sin(omega) * 0.5 * sqrt(2.0)
        val root = 2.0 * sqrt(amplitude) * alpha
        val a0 = (amplitude + 1.0) + (amplitude - 1.0) * cosine + root
        val float = legacyLowShelf(
            frequencyHz.toFloat(), gainDb.toFloat(), sampleRate.toInt()
        )
        return normalized(
            amplitude * ((amplitude + 1.0) - (amplitude - 1.0) * cosine + root),
            2.0 * amplitude * ((amplitude - 1.0) - (amplitude + 1.0) * cosine),
            amplitude * ((amplitude + 1.0) - (amplitude - 1.0) * cosine - root),
            a0,
            -2.0 * ((amplitude - 1.0) + (amplitude + 1.0) * cosine),
            (amplitude + 1.0) + (amplitude - 1.0) * cosine - root,
            float
        )
    }

    /** Jury stability test for 1 + a1*z^-1 + a2*z^-2. */
    fun isStable(a1: Double, a2: Double): Boolean =
        a1.isFinite() && a2.isFinite() &&
            abs(a2) < 1.0 &&
            1.0 + a1 + a2 > 0.0 &&
            1.0 - a1 + a2 > 0.0

    private fun legacyPeaking(hz: Float, db: Float, sampleRate: Int): FloatBiquadCoefficients {
        val safeHz = hz.coerceIn(1f, sampleRate * 0.45f)
        val a = 10.0.pow(db / 40.0).toFloat()
        val w = (2.0 * PI * safeHz / sampleRate).toFloat()
        val alpha = sin(w) / 2f
        val c = cos(w)
        val a0 = 1f + alpha / a
        return FloatBiquadCoefficients(
            (1f + alpha * a) / a0, (-2f * c) / a0, (1f - alpha * a) / a0,
            (-2f * c) / a0, (1f - alpha / a) / a0
        )
    }

    private fun legacyLowShelf(hz: Float, db: Float, sampleRate: Int): FloatBiquadCoefficients {
        val safeHz = hz.coerceIn(1f, sampleRate * 0.45f)
        val a = 10.0.pow(db / 40.0).toFloat()
        val w = (2.0 * PI * safeHz / sampleRate).toFloat()
        val c = cos(w)
        val s = sin(w)
        val alpha = s * 0.5f * sqrt(2f)
        val root = 2f * sqrt(a) * alpha
        val a0 = (a + 1f) + (a - 1f) * c + root
        return FloatBiquadCoefficients(
            (a * ((a + 1f) - (a - 1f) * c + root)) / a0,
            (2f * a * ((a - 1f) - (a + 1f) * c)) / a0,
            (a * ((a + 1f) - (a - 1f) * c - root)) / a0,
            (-2f * ((a - 1f) + (a + 1f) * c)) / a0,
            ((a + 1f) + (a - 1f) * c - root) / a0
        )
    }

    private fun normalized(
        b0: Double, b1: Double, b2: Double,
        a0: Double, a1: Double, a2: Double,
        float: FloatBiquadCoefficients
    ): BiquadCoefficients {
        require(a0.isFinite() && abs(a0) > 1e-15)
        val result = BiquadCoefficients(b0 / a0, b1 / a0, b2 / a0, a1 / a0, a2 / a0, float)
        require(isStable(result.a1, result.a2)) { "Unstable biquad poles" }
        return result
    }
}
