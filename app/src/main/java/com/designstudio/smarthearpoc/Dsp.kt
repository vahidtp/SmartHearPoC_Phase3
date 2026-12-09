package com.designstudio.smarthearpoc

import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.ceil
import kotlin.math.cos
import kotlin.math.exp
import kotlin.math.log10
import kotlin.math.pow
import kotlin.math.sin
import kotlin.math.sqrt

/** In-place radix-2 complex FFT (double precision). Used only by the latency analyser, never on the audio thread. */
object Fft {
    fun nextPow2(n: Int): Int {
        var p = 1
        while (p < n) p = p shl 1
        return p
    }

    fun transform(re: DoubleArray, im: DoubleArray, inverse: Boolean) {
        val n = re.size
        require(n and (n - 1) == 0) { "FFT size must be a power of two" }
        var j = 0
        for (i in 1 until n) {
            var bit = n shr 1
            while ((j and bit) != 0) {
                j = j xor bit
                bit = bit shr 1
            }
            j = j xor bit
            if (i < j) {
                val tr = re[i]; re[i] = re[j]; re[j] = tr
                val ti = im[i]; im[i] = im[j]; im[j] = ti
            }
        }
        var len = 2
        while (len <= n) {
            val ang = 2.0 * PI / len * (if (inverse) 1.0 else -1.0)
            val wr = cos(ang)
            val wi = sin(ang)
            val half = len / 2
            var i = 0
            while (i < n) {
                var cr = 1.0
                var ci = 0.0
                for (k in 0 until half) {
                    val a = i + k
                    val b = a + half
                    val vr = re[b] * cr - im[b] * ci
                    val vi = re[b] * ci + im[b] * cr
                    re[b] = re[a] - vr
                    im[b] = im[a] - vi
                    re[a] += vr
                    im[a] += vi
                    val ncr = cr * wr - ci * wi
                    ci = cr * wi + ci * wr
                    cr = ncr
                }
                i += len
            }
            len = len shl 1
        }
        if (inverse) {
            for (i in 0 until n) {
                re[i] = re[i] / n.toDouble()
                im[i] = im[i] / n.toDouble()
            }
        }
    }
}

/** Second-order IIR section (RBJ cookbook), transposed direct form II, double precision state. */
class Biquad(
    private val b0: Double, private val b1: Double, private val b2: Double,
    private val a1: Double, private val a2: Double
) {
    private var z1 = 0.0
    private var z2 = 0.0

    fun reset() {
        z1 = 0.0
        z2 = 0.0
    }

    fun process(buf: FloatArray, n: Int) {
        for (i in 0 until n) {
            val x = buf[i].toDouble()
            val y = b0 * x + z1
            z1 = b1 * x - a1 * y + z2
            z2 = b2 * x - a2 * y
            buf[i] = y.toFloat()
        }
    }

    /** Analytic magnitude response in dB at [freq] for sample rate [rate]. */
    fun magnitudeDb(freq: Double, rate: Int): Double {
        val w = 2 * PI * freq / rate
        val c1 = cos(w); val s1 = sin(w)
        val c2 = cos(2 * w); val s2 = sin(2 * w)
        val nr = b0 + b1 * c1 + b2 * c2
        val ni = -(b1 * s1 + b2 * s2)
        val dr = 1.0 + a1 * c1 + a2 * c2
        val di = -(a1 * s1 + a2 * s2)
        val mag = sqrt((nr * nr + ni * ni) / (dr * dr + di * di))
        return 20 * log10(mag)
    }

    companion object {
        fun highPass(rate: Int, freq: Double, q: Double): Biquad {
            val w0 = 2 * PI * freq / rate
            val alpha = sin(w0) / (2 * q)
            val c = cos(w0)
            val a0 = 1 + alpha
            return Biquad((1 + c) / 2 / a0, -(1 + c) / a0, (1 + c) / 2 / a0, -2 * c / a0, (1 - alpha) / a0)
        }

        fun peaking(rate: Int, freq: Double, q: Double, gainDb: Double): Biquad {
            val a = 10.0.pow(gainDb / 40)
            val w0 = 2 * PI * freq / rate
            val alpha = sin(w0) / (2 * q)
            val c = cos(w0)
            val a0 = 1 + alpha / a
            return Biquad((1 + alpha * a) / a0, -2 * c / a0, (1 - alpha * a) / a0, -2 * c / a0, (1 - alpha / a) / a0)
        }
    }
}

/**
 * "Clarity EQ" experiment: a gentle low cut (120 Hz) to remove rumble/handling noise plus a +4 dB presence
 * boost around 2.8 kHz where consonant cues live. This is simple spectral shaping, NOT noise suppression
 * and NOT a hearing-loss correction. Its response is deterministic and can be checked analytically.
 */
class ClarityEq(private val rate: Int) {
    private val sections = listOf(
        Biquad.highPass(rate, 120.0, 0.707),
        Biquad.peaking(rate, 2800.0, 0.8, 4.0)
    )

    fun reset() = sections.forEach { it.reset() }

    fun process(buf: FloatArray, n: Int) = sections.forEach { it.process(buf, n) }

    fun magnitudeDb(freq: Double): Double = sections.sumOf { it.magnitudeDb(freq, rate) }

    fun describe(): String = listOf(100.0, 250.0, 1000.0, 2800.0, 5000.0, 8000.0)
        .joinToString("  ") { "%.0fHz:%+.1fdB".format(it, magnitudeDb(it)) }
}

/**
 * Peak limiter with instant attack and exponential release, so peaks above [threshold] are scaled down
 * smoothly instead of being hard-clipped. It prevents digital clipping; it does NOT guarantee a safe sound
 * pressure level at the ear (that depends on phone volume, earbuds and fit).
 */
class SoftLimiter(rate: Int, private val threshold: Float = 0.89f, releaseMs: Double = 80.0) {
    private var gain = 1f
    private val release = exp(-1.0 / (releaseMs / 1000.0 * rate)).toFloat()
    var reductionEvents = 0L
        private set

    fun process(buf: FloatArray, n: Int) {
        for (i in 0 until n) {
            val x = buf[i]
            val a = abs(x)
            var g = 1f - (1f - gain) * release
            if (a * g > threshold) {
                g = threshold / a
                reductionEvents++
            }
            gain = g
            buf[i] = x * g
        }
    }
}

/** Small statistics helpers. */
object Stat {
    /** Nearest-rank percentile of an ASCENDING sorted list. */
    fun percentile(sorted: List<Double>, p: Double): Double {
        if (sorted.isEmpty()) return Double.NaN
        val idx = ceil(p / 100.0 * sorted.size).toInt().coerceIn(1, sorted.size) - 1
        return sorted[idx]
    }

    fun mean(v: List<Double>) = if (v.isEmpty()) Double.NaN else v.sum() / v.size

    fun stdev(v: List<Double>): Double {
        if (v.size < 2) return Double.NaN
        val m = mean(v)
        return sqrt(v.sumOf { (it - m) * (it - m) } / (v.size - 1))
    }
}

