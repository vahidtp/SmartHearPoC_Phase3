package com.designstudio.smarthearpoc

import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicInteger
import kotlin.math.PI
import kotlin.math.max
import kotlin.math.sin
import kotlin.math.sqrt

/**
 * Matched-filter detector: finds a known template inside a capture and reports its position (lag) with a
 * peak-to-noise ratio (PNR) so that weak or absent signals are REJECTED instead of producing random numbers.
 *
 * Phase 2 used a simple amplitude threshold, which fired on ambient noise/speech and gave latencies that were
 * essentially random (260-1501 ms). Correlating against a 40 ms chirp gives about 33 dB of processing gain and
 * is insensitive to ordinary noise, which has no correlation with the template.
 */
class MatchedFilter(private val template: FloatArray, maxSignal: Int, private val rate: Int) {

    /** [peak] is the normalised correlation coefficient (0..1) at [lagSamples]. */
    data class Result(val lagSamples: Int, val peak: Double, val pnr: Double, val valid: Boolean)

    private val size = Fft.nextPow2(maxSignal + template.size)
    private val templateEnergy = template.sumOf { it.toDouble() * it }
    private val tRe = DoubleArray(size)
    private val tIm = DoubleArray(size) // conjugated template spectrum

    init {
        for (i in template.indices) tRe[i] = template[i].toDouble()
        Fft.transform(tRe, tIm, false)
        for (i in 0 until size) tIm[i] = -tIm[i]
    }

    /**
     * [capture] holds [n] samples; the template is searched at lags 0..n-templateLength.
     * The correlation is NORMALISED by the local signal energy (correlation coefficient), so loud bursts
     * (claps, speech) do not drown a quieter chirp and amplitude differences do not matter.
     */
    fun analyze(capture: ShortArray, n: Int): Result {
        val tl = template.size
        val kMax = n - tl
        if (kMax <= 0) return Result(0, 0.0, 0.0, false)
        val re = DoubleArray(size)
        val im = DoubleArray(size)
        var mean = 0.0
        for (i in 0 until n) mean += capture[i]
        mean /= n
        val prefix = DoubleArray(n + 1) // running signal energy for normalisation
        for (i in 0 until n) {
            val v = capture[i] - mean
            re[i] = v
            prefix[i + 1] = prefix[i] + v * v
        }
        Fft.transform(re, im, false)
        for (i in 0 until size) {
            val a = re[i]; val b = im[i]
            re[i] = a * tRe[i] - b * tIm[i]
            im[i] = a * tIm[i] + b * tRe[i]
        }
        Fft.transform(re, im, true)

        var best = 0
        var bestV = 0.0
        for (k in 0..kMax) {
            val es = prefix[k + tl] - prefix[k]
            val v = if (es > 1e-6) re[k] / sqrt(es * templateEnergy) else 0.0
            re[k] = v
            val av = kotlin.math.abs(v)
            if (av > bestV) { bestV = av; best = k }
        }
        val excl = rate * 3 / 1000
        var sumSq = 0.0
        var cnt = 0
        for (k in 0..kMax) {
            if (kotlin.math.abs(k - best) <= excl) continue
            sumSq += re[k] * re[k]
            cnt++
        }
        val rms = if (cnt > 0) sqrt(sumSq / cnt) else 0.0
        val pnr = if (rms > 1e-9) bestV / rms else 0.0
        return Result(best, bestV, pnr, pnr >= MIN_PNR)
    }

    companion object {
        /** A peak this many times above the correlation noise floor is accepted. Pure noise peaks at about 4-5x (measured 5.2 in self-test). */
        const val MIN_PNR = 8.0

        /** 40 ms linear chirp 1.5 -> 7.5 kHz with a Hann window, peak amplitude 1.0. */
        fun makeChirp(rate: Int): FloatArray {
            val len = rate * 40 / 1000
            val t = len.toDouble() / rate
            val f0 = 1500.0
            val f1 = minOf(7500.0, rate * 0.45)
            return FloatArray(len) { i ->
                val x = i.toDouble() / rate
                val phase = 2 * PI * (f0 * x + (f1 - f0) / (2 * t) * x * x)
                val w = 0.5 * (1 - kotlin.math.cos(2 * PI * i / (len - 1)))
                (sin(phase) * w).toFloat()
            }
        }
    }
}

/**
 * Loop-back latency measurement driven from the audio thread (no allocation, no heavy math there).
 *
 * Per trial: a chirp is written to the output (-> earbud). The user holds the earbud against the phone's
 * microphone. The captured stream from the chirp's first output chunk onward is saved; a worker thread then
 * finds the chirp with the matched filter. Latency = lag in captured SAMPLES / sample rate. Because it counts
 * samples of the capture stream rather than wall-clock time, it is immune to read/write bursts and thread
 * wake-up jitter (the main flaw of the Phase 2 timer-based test).
 *
 * What the number represents: output path (our queue + Bluetooth + earbud) + air gap + microphone path
 * (HAL + our capture buffering), measured from the moment the chirp is handed to AudioTrack. A live sound
 * crosses the same stages in the opposite order, so this approximates mic-to-earbud latency to within about
 * one chunk. Passthrough is muted while testing.
 */
class LatencyTest(
    private val rate: Int,
    private val chunk: Int,
    private val trials: Int,
    private val windowMs: Int = 1600,
    private val settleMs: Int = 1500,
    private val gapMs: Int = 400
) {
    private enum class Phase { SETTLE, TRIAL, GAP, DRAIN }

    class Trial(
        val lagMs: Double, val pnr: Double, val valid: Boolean,
        val queueMs: Double, val backlogMs: Double, val platformMs: Double
    )

    private val template = MatchedFilter.makeChirp(rate)
    private val chirpOut = ShortArray(template.size) { (template[it] * 0.6f * 32767f).toInt().toShort() }
    private val windowSamples = rate * windowMs / 1000
    private val filter = MatchedFilter(template, windowSamples, rate)
    private val buffers = Array(3) { ShortArray(windowSamples) }
    private val executor = Executors.newSingleThreadExecutor { r -> Thread(r, "SmartHearPoC-latency").apply { isDaemon = true; priority = Thread.MIN_PRIORITY } }
    private val pending = AtomicInteger(0)
    private val results = arrayOfNulls<Trial>(trials)

    private var phase = Phase.SETTLE
    private var elapsedFrames = 0L
    private var trialIdx = 0
    private var chirpPos = 0
    private var capFill = 0
    private var curQueueMs = Double.NaN
    private var curBacklogMs = Double.NaN
    private var curPlatformMs = Double.NaN

    var logger: (String) -> Unit = {}

    fun isFinished() = phase == Phase.DRAIN && pending.get() == 0
    fun shutdown() { executor.shutdownNow() }

    /** Audio thread. Fills [out] with silence/chirp and captures [inBuf]. */
    fun process(inBuf: ShortArray, n: Int, out: ShortArray, queueMs: Double, backlogMs: Double, platformMs: Double) {
        out.fill(0.toShort(), 0, n)
        when (phase) {
            Phase.SETTLE -> {
                elapsedFrames += n
                if (elapsedFrames >= rate.toLong() * settleMs / 1000) beginTrial()
            }
            Phase.TRIAL -> {
                if (chirpPos == 0 && capFill == 0) {
                    curQueueMs = queueMs; curBacklogMs = backlogMs; curPlatformMs = platformMs
                }
                val c = minOf(n, chirpOut.size - chirpPos)
                if (c > 0) {
                    System.arraycopy(chirpOut, chirpPos, out, 0, c)
                    chirpPos += c
                }
                val buf = buffers[trialIdx % buffers.size]
                val k = minOf(n, windowSamples - capFill)
                System.arraycopy(inBuf, 0, buf, capFill, k)
                capFill += k
                if (capFill >= windowSamples) submit(buf)
            }
            Phase.GAP -> {
                elapsedFrames += n
                if (elapsedFrames >= rate.toLong() * gapMs / 1000) {
                    if (trialIdx >= trials) phase = Phase.DRAIN else beginTrial()
                }
            }
            Phase.DRAIN -> Unit
        }
    }

    private fun beginTrial() {
        phase = Phase.TRIAL
        chirpPos = 0
        capFill = 0
    }

    private fun submit(buf: ShortArray) {
        val idx = trialIdx
        val q = curQueueMs; val b = curBacklogMs; val p = curPlatformMs
        pending.incrementAndGet()
        try {
            executor.execute {
                try {
                    val r = filter.analyze(buf, windowSamples)
                    val ms = r.lagSamples * 1000.0 / rate
                    results[idx] = Trial(ms, r.pnr, r.valid, q, b, p)
                    logger("Trial ${idx + 1}/$trials: " +
                        if (r.valid) "chirp found at %.1f ms (PNR %.1f)".format(ms, r.pnr)
                        else "NOT detected (best PNR %.1f < %.0f) - hold the earbud right against the mic, raise earbud volume".format(r.pnr, MatchedFilter.MIN_PNR))
                } catch (e: Throwable) {
                    logger("Trial ${idx + 1}: analysis error ${e.javaClass.simpleName}: ${e.message}")
                } finally {
                    pending.decrementAndGet()
                }
            }
        } catch (e: Exception) {
            pending.decrementAndGet()
        }
        trialIdx++
        phase = Phase.GAP
        elapsedFrames = 0
    }

    fun summary(): String {
        val done = results.filterNotNull()
        val valid = done.filter { it.valid }
        if (valid.isEmpty()) return "no valid detections in ${done.size} trials (earbud not coupled to the mic, or volume too low)"
        val lat = valid.map { it.lagMs }.sorted()
        val chunkMs = chunk * 1000.0 / rate
        val q = valid.map { it.queueMs }.filter { !it.isNaN() }.sorted()
        val b = valid.map { it.backlogMs }.filter { !it.isNaN() }.sorted()
        val medianQ = if (q.isEmpty()) Double.NaN else Stat.percentile(q, 50.0)
        val medianB = if (b.isEmpty()) Double.NaN else Stat.percentile(b, 50.0)
        val med = Stat.percentile(lat, 50.0)
        val appPart = chunkMs + (if (medianQ.isNaN()) 0.0 else medianQ) + (if (medianB.isNaN()) 0.0 else medianB)
        return buildString {
            appendLine("%d valid / %d trials (%d rejected)".format(valid.size, done.size, done.size - valid.size))
            appendLine("  min %.1f | median %.1f | mean %.1f | p95 %.1f | max %.1f | stdev %.1f  (ms)".format(
                lat.first(), med, Stat.mean(lat), Stat.percentile(lat, 95.0), lat.last(), Stat.stdev(lat)))
            appendLine("  median detection PNR %.0f (accept >= %.0f)".format(Stat.percentile(valid.map { it.pnr }.sorted(), 50.0), MatchedFilter.MIN_PNR))
            appendLine("  Breakdown of the median:")
            appendLine("    app capture chunk        : %.1f ms".format(chunkMs))
            appendLine("    app input backlog        : " + (if (medianB.isNaN()) "n/a (timestamps unsupported)" else "%.1f ms".format(medianB)))
            appendLine("    app output queue         : " + (if (medianQ.isNaN()) "n/a" else "%.1f ms".format(medianQ)))
            appendLine("    app-controlled subtotal  : %.1f ms".format(appPart))
            appendLine("    remainder (derived)      : %.1f ms  = Bluetooth codec/radio/earbud + audio HAL + mic hardware + anything unmeasured".format(med - appPart))
            append("  Uncertainty: about +/-%.0f ms systematic (chunk alignment), +/-1 ms sample/acoustic; spread between trials = stdev above.".format(chunkMs))
        }
    }
}
