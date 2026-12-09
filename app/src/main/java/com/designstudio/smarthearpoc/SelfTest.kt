package com.designstudio.smarthearpoc

import java.util.Random
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.log10
import kotlin.math.max
import kotlin.math.sin
import kotlin.math.sqrt

/**
 * Numerical self-tests for the DSP and the latency detector, using synthetic signals only (no microphone,
 * no Bluetooth). They prove the ALGORITHMS are correct; they say nothing about the phone's audio route or
 * real latency. Runs on a PC JVM and on the phone (button "DSP self-test").
 */
object SelfTest {

    class Check(val name: String, val pass: Boolean, val detail: String)

    fun runAll(rate: Int = 48000): List<Check> {
        val out = ArrayList<Check>()
        out += fftRoundTrip()
        out += analyzerAccuracy(rate)
        out += analyzerRejectsNoise(rate)
        out += analyzerWithLoudInterference(rate)
        out += limiter(rate)
        out += eqResponse(rate)
        out += biquadStability(rate)
        out += statistics()
        return out
    }

    fun format(checks: List<Check>): String = buildString {
        checks.forEach { appendLine("${if (it.pass) "PASS" else "FAIL"}  ${it.name}: ${it.detail}") }
        append("${checks.count { it.pass }}/${checks.size} passed")
    }

    private fun fftRoundTrip(): Check {
        val n = 4096
        val r = Random(1)
        val re = DoubleArray(n) { r.nextGaussian() }
        val orig = re.copyOf()
        val im = DoubleArray(n)
        Fft.transform(re, im, false)
        Fft.transform(re, im, true)
        var err = 0.0
        for (i in 0 until n) err = max(err, abs(re[i] - orig[i]))
        return Check("FFT round trip", err < 1e-9, "max error %.2e".format(err))
    }

    private fun synth(rate: Int, window: Int, delay: Int, chirpAmp: Double, noiseSigma: Double, rnd: Random,
                      burst: Boolean = false): ShortArray {
        val tpl = MatchedFilter.makeChirp(rate)
        val x = DoubleArray(window) { rnd.nextGaussian() * noiseSigma }
        for (i in tpl.indices) if (delay + i < window) x[delay + i] += tpl[i] * chirpAmp
        if (burst) { // loud broadband interference (like a clap or speech burst) away from the chirp
            val start = (delay + rate / 2).coerceAtMost(window - rate / 10)
            for (i in 0 until rate / 10) x[start + i] += rnd.nextGaussian() * 8000.0
        }
        return ShortArray(window) { x[it].coerceIn(-32768.0, 32767.0).toInt().toShort() }
    }

    private fun analyzerAccuracy(rate: Int): Check {
        val window = rate * 1600 / 1000
        val mf = MatchedFilter(MatchedFilter.makeChirp(rate), window, rate)
        val rnd = Random(7)
        var worst = 0
        var misses = 0
        val cases = listOf(1200.0 to 300.0, 300.0 to 300.0, 150.0 to 300.0) // chirp amp : noise sigma (per-sample SNR +12, 0, -6 dB)
        var total = 0
        for ((amp, sigma) in cases) repeat(10) {
            val delay = 2000 + rnd.nextInt(window - 2000 - rate / 10)
            val cap = synth(rate, window, delay, amp, sigma, rnd)
            val res = mf.analyze(cap, window)
            total++
            if (!res.valid) misses++ else worst = max(worst, abs(res.lagSamples - delay))
        }
        return Check("Chirp detector accuracy (30 synthetic captures, SNR +12/0/-6 dB per sample)",
            misses == 0 && worst <= 1, "$misses missed, worst error $worst sample(s) = %.3f ms".format(worst * 1000.0 / rate))
    }

    private fun analyzerRejectsNoise(rate: Int): Check {
        val window = rate * 1600 / 1000
        val mf = MatchedFilter(MatchedFilter.makeChirp(rate), window, rate)
        val rnd = Random(11)
        var falsePos = 0
        var maxPnr = 0.0
        repeat(40) {
            val cap = ShortArray(window) { (rnd.nextGaussian() * 500).toInt().toShort() }
            val r = mf.analyze(cap, window)
            if (r.valid) falsePos++
            maxPnr = max(maxPnr, r.pnr)
        }
        return Check("Detector rejects noise-only captures (40 trials)", falsePos == 0,
            "$falsePos false detections, highest noise PNR %.1f (accept threshold %.0f)".format(maxPnr, MatchedFilter.MIN_PNR))
    }

    private fun analyzerWithLoudInterference(rate: Int): Check {
        val window = rate * 1600 / 1000
        val mf = MatchedFilter(MatchedFilter.makeChirp(rate), window, rate)
        val rnd = Random(13)
        var bad = 0
        repeat(10) {
            val delay = 3000 + rnd.nextInt(window / 3)
            val cap = synth(rate, window, delay, 1000.0, 300.0, rnd, burst = true)
            val r = mf.analyze(cap, window)
            if (!r.valid || abs(r.lagSamples - delay) > 1) bad++
        }
        return Check("Detector ignores a loud 100 ms noise burst (10 captures)", bad == 0, "$bad wrong")
    }

    private fun limiter(rate: Int): Check {
        val lim = SoftLimiter(rate)
        val n = rate / 2
        val loud = FloatArray(n) { (4.0 * sin(2 * PI * 440.0 * it / rate)).toFloat() }
        lim.process(loud, n)
        var peak = 0f
        for (v in loud) peak = max(peak, abs(v))
        val lim2 = SoftLimiter(rate)
        val quiet = FloatArray(n) { (0.2 * sin(2 * PI * 440.0 * it / rate)).toFloat() }
        val ref = quiet.copyOf()
        lim2.process(quiet, n)
        var diff = 0f
        for (i in 0 until n) diff = max(diff, abs(quiet[i] - ref[i]))
        return Check("Limiter", peak <= 0.8901f && diff < 1e-6f,
            "x4 overdrive peak -> %.3f (limit 0.890); quiet signal changed by %.1e".format(peak, diff))
    }

    private fun eqResponse(rate: Int): Check {
        val eq = ClarityEq(rate)
        val freqs = listOf(100.0, 250.0, 1000.0, 2800.0, 5000.0, 8000.0)
        var worst = 0.0
        val lines = ArrayList<String>()
        for (f in freqs) {
            val n = rate
            val buf = FloatArray(n) { (0.1 * sin(2 * PI * f * it / rate)).toFloat() }
            eq.reset()
            eq.process(buf, n)
            var sumSq = 0.0
            val from = n / 2
            for (i in from until n) sumSq += buf[i] * buf[i]
            val measured = 20 * log10(sqrt(sumSq / (n - from)) / (0.1 / sqrt(2.0)))
            val design = eq.magnitudeDb(f)
            worst = max(worst, abs(measured - design))
            lines += "%.0fHz %+.1f dB".format(f, measured)
        }
        return Check("Clarity EQ response (filtered sines vs analytic design)", worst < 0.3,
            lines.joinToString(", ") + "; worst deviation %.2f dB".format(worst))
    }

    private fun biquadStability(rate: Int): Check {
        val eq = ClarityEq(rate)
        val rnd = Random(3)
        val buf = FloatArray(rate * 5) { (rnd.nextGaussian() * 0.3).toFloat() }
        eq.process(buf, buf.size)
        val ok = buf.all { it.isFinite() && abs(it) < 10f }
        return Check("EQ stability on 5 s of white noise", ok, if (ok) "finite and bounded" else "NaN/inf/overflow")
    }

    private fun statistics(): Check {
        val v = (1..20).map { it.toDouble() }
        val p95 = Stat.percentile(v, 95.0)
        val med = Stat.percentile(v, 50.0)
        return Check("Percentile helper (1..20)", p95 == 19.0 && med == 10.0, "p50=$med (nearest-rank), p95=$p95")
    }
}
