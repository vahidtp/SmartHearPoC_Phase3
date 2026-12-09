package com.designstudio.smarthearpoc

import android.Manifest
import android.annotation.SuppressLint
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.PackageManager
import android.media.AudioAttributes
import android.media.AudioDeviceCallback
import android.media.AudioDeviceInfo
import android.media.AudioFocusRequest
import android.media.AudioFormat
import android.media.AudioManager
import android.media.AudioRecord
import android.media.AudioRouting
import android.media.AudioTimestamp
import android.media.AudioTrack
import android.media.MediaRecorder
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.os.Process
import android.os.SystemClock
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong
import kotlin.math.abs
import kotlin.math.max

/**
 * Phone microphone -> (gain, optional clarity EQ, limiter) -> Bluetooth earbuds, using AudioRecord + AudioTrack.
 *
 * Phase 3 additions (all selectable; the Phase 2 behaviour is still available as "legacy" buffering):
 *  - input source selection (MIC / VOICE_PERFORMANCE / UNPROCESSED / VOICE_RECOGNITION)
 *  - regulated output queue: warm-up that discards stale capture while the Bluetooth sink starts, then a
 *    constant, configurable queue depth (instead of a standing queue equal to the sink start-up delay)
 *  - capture-backlog trimming, scheduling/DSP timing statistics, platform timestamps
 *  - optional ADPF performance hint, optional clarity EQ, peak limiter
 *  - matched-filter loop-back latency test with percentile statistics
 *
 * Design rules
 *  - The built-in microphone is requested with AudioRecord.setPreferredDevice(); the route actually
 *    chosen by Android is read back with getRoutedDevice() and reported as VERIFIED / MISMATCH / UNKNOWN.
 *  - The output is requested with AudioTrack.setPreferredDevice() (Bluetooth media output, or wired if allowed).
 *    The phone speaker is never requested. If Android routes the output anywhere else, or the output device
 *    disappears, the pipeline is torn down immediately so the mic can never play out of the phone speaker.
 *  - The communication mode / SCO is NOT used.
 *  - Control methods (start/stop/...) must be called on the main thread. The audio loop runs on its own thread.
 *  - No audio is stored, logged or sent anywhere. Only counters and peak levels are kept.
 */
class AudioEngine(context: Context) {

    enum class State { IDLE, RUNNING, WAITING_FOR_DEVICE, INTERRUPTED, ERROR }

    data class Config(
        val requireBluetooth: Boolean = true,
        val gain: Float = 1.0f,
        /** MediaRecorder.AudioSource.* */
        val audioSource: Int = MediaRecorder.AudioSource.MIC,
        /** Capture/write chunk = native frames-per-buffer x this. */
        val chunkMultiplier: Int = 1,
        /** 0 = Phase 2 legacy buffering (AudioTrack min x [legacyBufferMultiplier], unregulated). >0 = regulated queue target in ms. */
        val outputTargetMs: Int = 0,
        val legacyBufferMultiplier: Int = 2,
        val perfHint: Boolean = false,
        val clarityEq: Boolean = false
    )

    /** Lock-free running aggregate (sum / count / max). */
    private class Agg {
        private val sum = AtomicLong()
        private val n = AtomicLong()
        private val mx = AtomicLong()
        fun add(v: Long) { sum.addAndGet(v); n.incrementAndGet(); mx.updateAndGet { if (v > it) v else it } }
        fun avg() = if (n.get() == 0L) Double.NaN else sum.get().toDouble() / n.get()
        fun max() = mx.get()
        fun count() = n.get()
        fun reset() { sum.set(0); n.set(0); mx.set(0) }
    }

    private class PocException(message: String) : Exception(message)

    private enum class FocusResult { GRANTED, DELAYED, FAILED }

    private val appContext = context.applicationContext
    private val am = appContext.getSystemService(Context.AUDIO_SERVICE) as AudioManager
    private val main = Handler(Looper.getMainLooper())

    @Volatile var state = State.IDLE
        private set
    @Volatile var message = "Not started"
        private set
    @Volatile var armed = false
        private set

    /** Called on the main thread whenever state/message changes. */
    var stateListener: ((State, String) -> Unit)? = null
    /** Called on the main thread after an unrecoverable error (pipeline already released). */
    var onFatalError: (() -> Unit)? = null

    private var config = Config(true, 1.0f, 2)
    private var resumeAutomatically = false
    private var hasFocus = false
    private var focusRequest: AudioFocusRequest? = null
    private var listenersRegistered = false
    private var restartAttempts = 0
    private var pipelineStartedAtMs = 0L
    private var pipelineStarts = 0

    // ---- pipeline objects (main thread owns them; the audio thread receives local references) ----
    private var record: AudioRecord? = null
    private var track: AudioTrack? = null
    private var thread: Thread? = null
    @Volatile private var running = false
    private var inputDevice: AudioDeviceInfo? = null
    private var outputDevice: AudioDeviceInfo? = null
    private var recRoutingListener: AudioRouting.OnRoutingChangedListener? = null
    private var trkRoutingListener: AudioRouting.OnRoutingChangedListener? = null

    // ---- statistics (written by the audio thread, read by the UI) ----
    @Volatile private var sampleRate = 0
    @Volatile private var chunkFrames = 0
    private val framesRead = AtomicLong()
    private val framesWritten = AtomicLong()
    private val readErrors = AtomicInteger()
    private val jitterEvents = AtomicInteger()
    private val peakSincePoll = AtomicInteger()
    @Volatile private var silentChunks = 0
    @Volatile private var lastPeakReported = 0
    @Volatile var inputVerdict = "n/a"
        private set
    @Volatile var outputVerdict = "n/a"
        private set
    @Volatile private var latencyTest: LatencyTest? = null
    @Volatile private var latencySummary = "not run"

    // ---- Phase 3 live controls (safe to change while running) ----
    @Volatile private var liveGain = 1.0f
    @Volatile private var liveClarityEq = false
    fun setGain(g: Float) { liveGain = g; log("Gain changed to ${g}x (live)") }
    fun setClarityEq(on: Boolean) { liveClarityEq = on; log("Clarity EQ ${if (on) "ON" else "OFF"} (live)") }

    // ---- Phase 3 regulated-queue / instrumentation state ----
    @Volatile private var regulated = false
    @Volatile private var targetFrames = 0
    @Volatile private var capacityFrames = 0
    @Volatile private var effectiveBufferFrames = 0
    @Volatile private var warmupMs = -1L
    @Volatile private var warmupTimedOut = false
    private val refills = AtomicInteger()
    private val resyncs = AtomicInteger()
    private val underrunBumps = AtomicInteger()
    private val dspNs = Agg()
    private val readWaitNs = Agg()
    private val writeNs = Agg()
    private val queueFramesAgg = Agg()
    private val backlogFramesAgg = Agg()
    private val platformDelayUsAgg = Agg()
    private val workSpikes = AtomicInteger()
    private val latePeriods2x = AtomicInteger()
    private val latePeriods8x = AtomicInteger()
    @Volatile private var queueNowFrames = 0L
    @Volatile private var backlogNowFrames = -1L
    @Volatile private var platformDelayNowMs = Double.NaN
    @Volatile private var timestampsUnsupported = false
    @Volatile private var hintStatus = "off"
    @Volatile private var configSummary = ""
    private var chunkMsCache = 0.0
    private val clarityDescription by lazy { ClarityEq(48000).describe() }

    private val attrs = AudioAttributes.Builder()
        .setUsage(AudioAttributes.USAGE_MEDIA)
        .setContentType(AudioAttributes.CONTENT_TYPE_MUSIC)
        .build()

    // ------------------------------------------------------------------------------------------
    // Public control API (main thread)
    // ------------------------------------------------------------------------------------------

    fun start(cfg: Config) {
        if (armed) {
            if (record == null) {
                log("Start pressed while armed but not running - retrying pipeline start")
                resumeAutomatically = true
                startPipeline()
            } else {
                log("Start ignored: already running")
            }
            return
        }
        config = cfg
        liveGain = cfg.gain
        liveClarityEq = cfg.clarityEq
        armed = true
        resumeAutomatically = true
        restartAttempts = 0
        registerSystemListeners()
        log("Start requested: requireBluetooth=${cfg.requireBluetooth}, gain=${cfg.gain}x, source=${sourceName(cfg.audioSource)}, " +
            "chunk=${cfg.chunkMultiplier}x, output=${if (cfg.outputTargetMs > 0) "regulated ${cfg.outputTargetMs} ms" else "legacy min x${cfg.legacyBufferMultiplier}"}, " +
            "perfHint=${cfg.perfHint}, clarityEq=${cfg.clarityEq}")
        startPipeline()
    }

    /** User-initiated stop. Idempotent. Releases every audio resource. */
    fun stop(reason: String = "Stopped by user") {
        armed = false
        resumeAutomatically = false
        main.removeCallbacks(restartRunnable)
        teardownPipeline(abandonFocus = true)
        unregisterSystemListeners()
        if (state != State.IDLE || message != reason) setState(State.IDLE, reason)
    }

    /** For service teardown: releases everything but keeps an ERROR state visible. */
    fun releaseIfArmed() {
        if (armed) stop("Service destroyed")
    }

    fun startLatencyTest(trials: Int = 20) {
        if (state != State.RUNNING || record == null) {
            log("Latency test needs state RUNNING (start listening first)")
            return
        }
        if (latencyTest != null) {
            log("Latency test already in progress")
            return
        }
        val lt = LatencyTest(sampleRate, chunkFrames, trials)
        lt.logger = { PocBus.log(it) }
        latencySummary = "running: $trials chirps, about ${(1.5 + trials * 2.0).toInt()} s. Hold an earbud against the phone microphone; passthrough is muted."
        latencyTest = lt
        log("Latency test started: $trials chirps (matched-filter detection), passthrough muted")
    }

    // ------------------------------------------------------------------------------------------
    // Pipeline start / teardown
    // ------------------------------------------------------------------------------------------

    @SuppressLint("MissingPermission") // checked explicitly below
    private fun startPipeline() {
        if (record != null) {
            log("startPipeline ignored: pipeline already exists")
            return
        }
        if (appContext.checkSelfPermission(Manifest.permission.RECORD_AUDIO) != PackageManager.PERMISSION_GRANTED) {
            fatal("RECORD_AUDIO permission is not granted")
            return
        }
        val mic = am.getDevices(AudioManager.GET_DEVICES_INPUTS).firstOrNull { DeviceUtils.isBuiltInMic(it) }
        if (mic == null) {
            fatal("Android reports no built-in microphone input device")
            return
        }
        val out = DeviceUtils.pickOutput(am, config.requireBluetooth)
        if (out == null) {
            resumeAutomatically = true
            val what = if (config.requireBluetooth) "Bluetooth earbuds" else "Bluetooth or wired headphones"
            setState(State.WAITING_FOR_DEVICE, "No $what connected for media output. Connect them; listening starts automatically. (Phone speaker is never used.)")
            return
        }
        when (requestFocus()) {
            FocusResult.GRANTED -> Unit
            FocusResult.DELAYED -> {
                resumeAutomatically = true
                setState(State.INTERRUPTED, "Audio focus delayed (call or another app is using audio). Will resume when released.")
                return
            }
            FocusResult.FAILED -> {
                resumeAutomatically = false
                setState(State.INTERRUPTED, "Audio focus request denied. Press Start to retry.")
                return
            }
        }

        var r: AudioRecord? = null
        var t: AudioTrack? = null
        try {
            val rate = am.getProperty(AudioManager.PROPERTY_OUTPUT_SAMPLE_RATE)?.toIntOrNull() ?: 48000
            val fpb = am.getProperty(AudioManager.PROPERTY_OUTPUT_FRAMES_PER_BUFFER)?.toIntOrNull() ?: 192
            val chunk = (fpb * config.chunkMultiplier).coerceIn(64, 4096)
            val isRegulated = config.outputTargetMs > 0

            val recMin = AudioRecord.getMinBufferSize(rate, AudioFormat.CHANNEL_IN_MONO, AudioFormat.ENCODING_PCM_16BIT)
            if (recMin <= 0) throw PocException("AudioRecord.getMinBufferSize returned $recMin for $rate Hz mono")
            val recBytes = maxOf(recMin, chunk * 2 * 4)

            val trkMin = AudioTrack.getMinBufferSize(rate, AudioFormat.CHANNEL_OUT_MONO, AudioFormat.ENCODING_PCM_16BIT)
            if (trkMin <= 0) throw PocException("AudioTrack.getMinBufferSize returned $trkMin for $rate Hz mono")

            var target = 0
            var cap = 0
            val trkBytes: Int
            if (isRegulated) {
                val wanted = config.outputTargetMs * rate / 1000
                target = ((wanted + chunk - 1) / chunk) * chunk
                cap = target + 2 * chunk
                // Large physical capacity (headroom for auto-increase); the EFFECTIVE size is limited below.
                trkBytes = maxOf(trkMin, (target * 2 + 4 * chunk) * 2)
            } else {
                trkBytes = maxOf(trkMin, chunk * 2 * 2) * config.legacyBufferMultiplier
            }

            r = AudioRecord.Builder()
                .setAudioSource(config.audioSource)
                .setAudioFormat(
                    AudioFormat.Builder()
                        .setEncoding(AudioFormat.ENCODING_PCM_16BIT)
                        .setSampleRate(rate)
                        .setChannelMask(AudioFormat.CHANNEL_IN_MONO)
                        .build()
                )
                .setBufferSizeInBytes(recBytes)
                .build()
            if (r.state != AudioRecord.STATE_INITIALIZED) throw PocException("AudioRecord failed to initialise (state=${r.state}); source ${sourceName(config.audioSource)} may be unsupported")
            val inPref = r.setPreferredDevice(mic)

            t = AudioTrack.Builder()
                .setAudioAttributes(attrs)
                .setAudioFormat(
                    AudioFormat.Builder()
                        .setEncoding(AudioFormat.ENCODING_PCM_16BIT)
                        .setSampleRate(rate)
                        .setChannelMask(AudioFormat.CHANNEL_OUT_MONO)
                        .build()
                )
                .setBufferSizeInBytes(trkBytes)
                .setTransferMode(AudioTrack.MODE_STREAM)
                .setPerformanceMode(AudioTrack.PERFORMANCE_MODE_LOW_LATENCY)
                .build()
            if (t.state != AudioTrack.STATE_INITIALIZED) throw PocException("AudioTrack failed to initialise (state=${t.state})")
            val outPref = t.setPreferredDevice(out)

            var effective = t.bufferSizeInFrames
            if (isRegulated) {
                val applied = t.setBufferSizeInFrames(cap)
                effective = if (applied > 0) applied else t.bufferSizeInFrames
                if (effective < target + chunk) {
                    // Android refused a buffer this small: shrink the target to what is really available.
                    val usable = ((effective - chunk) / chunk) * chunk
                    if (usable < chunk) throw PocException("AudioTrack effective buffer is only $effective frames; cannot regulate")
                    log("WARNING: requested effective buffer $cap frames, Android gave $effective; target reduced from $target to $usable frames")
                    target = usable
                    cap = effective
                }
            }

            log("Pipeline config: $rate Hz mono 16-bit, chunk=$chunk frames (%.1f ms), record buffer=%d frames".format(chunk * 1000.0 / rate, r.bufferSizeInFrames))
            log("AudioTrack: capacity=${t.bufferCapacityInFrames} frames, effective=$effective frames (%.1f ms), performance mode granted=${perfModeName(t)}, regulated=$isRegulated, target=$target frames (%.1f ms)".format(effective * 1000.0 / rate, target * 1000.0 / rate))
            log("Requested input : ${DeviceUtils.describe(mic)} source=${sourceName(config.audioSource)} -> setPreferredDevice returned $inPref")
            log("Requested output: ${DeviceUtils.describe(out)} -> setPreferredDevice returned $outPref")

            try {
                r.startRecording()
            } catch (e: IllegalStateException) {
                throw PocException("AudioRecord.startRecording threw: ${e.message}")
            }
            if (r.recordingState != AudioRecord.RECORDSTATE_RECORDING) {
                throw PocException("AudioRecord did not enter RECORDING state (microphone busy or blocked by Android)")
            }

            var pre = 0
            if (isRegulated) {
                // Prefill the queue with SILENCE up to the target (non-blocking, cannot deadlock).
                val z = ShortArray(chunk)
                var rem = target
                while (rem > 0) {
                    val w = t.write(z, 0, minOf(rem, chunk), AudioTrack.WRITE_NON_BLOCKING)
                    if (w <= 0) break
                    pre += w
                    rem -= w
                }
            } else {
                val prefill = ShortArray(chunk * 2) // Phase 2 behaviour, unchanged
                pre = maxOf(t.write(prefill, 0, prefill.size, AudioTrack.WRITE_BLOCKING), 0)
            }
            t.play()
            if (t.playState != AudioTrack.PLAYSTATE_PLAYING) throw PocException("AudioTrack did not enter PLAYING state")

            // commit
            sampleRate = rate
            chunkFrames = chunk
            chunkMsCache = chunk * 1000.0 / rate
            framesRead.set(0)
            framesWritten.set(pre.toLong())
            readErrors.set(0)
            jitterEvents.set(0)
            peakSincePoll.set(0)
            silentChunks = 0
            refills.set(0); resyncs.set(0); underrunBumps.set(0)
            workSpikes.set(0); latePeriods2x.set(0); latePeriods8x.set(0)
            dspNs.reset(); readWaitNs.reset(); writeNs.reset()
            queueFramesAgg.reset(); backlogFramesAgg.reset(); platformDelayUsAgg.reset()
            queueNowFrames = pre.toLong(); backlogNowFrames = -1; platformDelayNowMs = Double.NaN
            timestampsUnsupported = false; tsFailCount = 0
            warmupMs = -1; warmupTimedOut = false
            regulated = isRegulated
            targetFrames = target
            capacityFrames = t.bufferCapacityInFrames
            effectiveBufferFrames = effective
            configSummary = "source=${sourceName(config.audioSource)}, chunk=${config.chunkMultiplier}x ($chunk fr), " +
                (if (isRegulated) "output=regulated ${config.outputTargetMs} ms" else "output=legacy min x${config.legacyBufferMultiplier}") +
                ", perfHint=${config.perfHint}"
            inputVerdict = "PENDING"
            outputVerdict = "PENDING"
            lastLoggedIn = ""
            lastLoggedOut = ""
            inputDevice = mic
            outputDevice = out
            record = r
            track = t
            pipelineStarts++
            pipelineStartedAtMs = SystemClock.elapsedRealtime()
            running = true
            val rr = r
            val tt = t
            thread = Thread({ audioLoop(rr, tt, chunk, rate, isRegulated) }, "SmartHearPoC-audio").also { it.start() }

            val rl = AudioRouting.OnRoutingChangedListener { verifyRoutes("input routing changed") }
            val tl = AudioRouting.OnRoutingChangedListener { verifyRoutes("output routing changed") }
            recRoutingListener = rl
            trkRoutingListener = tl
            r.addOnRoutingChangedListener(rl, main)
            t.addOnRoutingChangedListener(tl, main)

            setState(State.RUNNING, if (isRegulated) "Warming up the Bluetooth sink, then capturing and playing. Routes are being verified..." else "Capturing and playing. Routes are being verified...")
            main.postDelayed({ verifyRoutes("400 ms check") }, 400)
            main.postDelayed({ verifyRoutes("1500 ms check") }, 1500)
        } catch (e: Exception) {
            try { r?.release() } catch (_: Exception) {}
            try { t?.release() } catch (_: Exception) {}
            record = null
            track = null
            if (e is PocException) fatal(e.message ?: "pipeline start failed") else fatal("Unexpected error starting pipeline", e)
        }
    }

    /** Stops the audio thread and releases AudioRecord/AudioTrack. Idempotent. Main thread. */
    private fun teardownPipeline(abandonFocus: Boolean) {
        running = false
        latencyTest?.let {
            it.shutdown()
            latencyTest = null
            latencySummary = "interrupted (pipeline stopped)"
        }
        val r = record
        val t = track
        val th = thread
        val rl = recRoutingListener
        val tl = trkRoutingListener
        if (r != null && rl != null) {
            try { r.removeOnRoutingChangedListener(rl) } catch (_: Exception) {}
        }
        if (t != null && tl != null) {
            try { t.removeOnRoutingChangedListener(tl) } catch (_: Exception) {}
        }
        recRoutingListener = null
        trkRoutingListener = null
        // Silence immediately, unblock any blocking read/write.
        try { r?.stop() } catch (_: Exception) {}
        try { t?.pause(); t?.flush() } catch (_: Exception) {}
        if (th != null && th !== Thread.currentThread()) {
            try { th.join(500) } catch (_: InterruptedException) {}
        }
        try { r?.release() } catch (_: Exception) {}
        try { t?.release() } catch (_: Exception) {}
        if (th != null && th.isAlive && th !== Thread.currentThread()) {
            try { th.join(500) } catch (_: InterruptedException) {}
            if (th.isAlive) log("WARNING: audio thread still alive after release")
        }
        if (r != null || t != null) log("Pipeline released (AudioRecord and AudioTrack)")
        record = null
        track = null
        thread = null
        inputDevice = null
        outputDevice = null
        if (abandonFocus) abandonFocusNow()
    }

    private fun fatal(msg: String, e: Throwable? = null) {
        val text = if (e != null) "$msg (${e.javaClass.simpleName}: ${e.message})" else msg
        armed = false
        resumeAutomatically = false
        main.removeCallbacks(restartRunnable)
        teardownPipeline(abandonFocus = true)
        unregisterSystemListeners()
        setState(State.ERROR, text)
        onFatalError?.invoke()
    }

    /** Output device lost / re-routed / focus lost: release everything, wait for the situation to clear. */
    private fun pauseForDevice(reason: String) {
        if (record == null) return
        teardownPipeline(abandonFocus = true)
        resumeAutomatically = true
        setState(State.WAITING_FOR_DEVICE, "$reason. Audio stopped (nothing is played on the phone speaker). Will resume when the device is back.")
    }

    // ------------------------------------------------------------------------------------------
    // Route verification
    // ------------------------------------------------------------------------------------------

    private var lastLoggedIn = ""
    private var lastLoggedOut = ""

    private fun verifyRoutes(reason: String) {
        val r = record ?: return
        val t = track ?: return
        val wantIn = inputDevice
        val wantOut = outputDevice
        val gotIn = r.routedDevice
        val gotOut = t.routedDevice

        inputVerdict = when {
            gotIn == null -> "UNKNOWN (Android reports no routed input device)"
            wantIn != null && gotIn.id == wantIn.id -> "VERIFIED built-in mic: ${DeviceUtils.describe(gotIn)}"
            else -> "MISMATCH: routed to ${DeviceUtils.describe(gotIn)}, requested ${DeviceUtils.describe(wantIn)}"
        }
        outputVerdict = when {
            gotOut == null -> "UNKNOWN (Android reports no routed output device)"
            wantOut != null && gotOut.id == wantOut.id -> "VERIFIED: ${DeviceUtils.describe(gotOut)}"
            else -> "MISMATCH: routed to ${DeviceUtils.describe(gotOut)}, requested ${DeviceUtils.describe(wantOut)}"
        }
        if (inputVerdict != lastLoggedIn) {
            lastLoggedIn = inputVerdict
            log("[$reason] INPUT  route: $inputVerdict")
        }
        if (outputVerdict != lastLoggedOut) {
            lastLoggedOut = outputVerdict
            log("[$reason] OUTPUT route: $outputVerdict")
        }
        if (gotOut != null && wantOut != null && gotOut.id != wantOut.id) {
            pauseForDevice("Output was re-routed to ${DeviceUtils.describe(gotOut)} instead of ${DeviceUtils.describe(wantOut)}")
        }
    }

    // ------------------------------------------------------------------------------------------
    // Audio thread
    // ------------------------------------------------------------------------------------------

    private var tsFailCount = 0

    private fun queuedFrames(t: AudioTrack): Long {
        val head = t.playbackHeadPosition.toLong() and 0xFFFFFFFFL
        return (framesWritten.get() - head) and 0xFFFFFFFFL
    }

    /** Frames the platform has captured but we have not read yet (input-side buffering). -1 if unavailable. */
    private fun captureBacklogFrames(r: AudioRecord, ts: AudioTimestamp, rate: Int): Long {
        if (timestampsUnsupported) return -1
        if (r.getTimestamp(ts, AudioTimestamp.TIMEBASE_MONOTONIC) != AudioRecord.SUCCESS) {
            if (++tsFailCount > 50) {
                timestampsUnsupported = true
                PocBus.log("AudioRecord.getTimestamp unavailable on this device/source: input backlog will show n/a")
            }
            return -1
        }
        tsFailCount = 0
        val hal = ts.framePosition + (System.nanoTime() - ts.nanoTime) * rate / 1_000_000_000L
        val b = hal - framesRead.get()
        return if (b < 0) 0 else b
    }

    /** Platform-reported delay between "written" and "presented" for the output, in ms. NaN if unavailable/implausible. */
    private fun platformDelayMs(t: AudioTrack, ts: AudioTimestamp, rate: Int): Double {
        if (!t.getTimestamp(ts)) return Double.NaN
        val presented = ts.framePosition + (System.nanoTime() - ts.nanoTime) * rate / 1_000_000_000L
        val ms = (framesWritten.get() - presented) * 1000.0 / rate
        return if (ms < -50.0 || ms > 3000.0) Double.NaN else ms
    }

    private fun writeSilence(t: AudioTrack, zeros: ShortArray, frames: Long, chunk: Int) {
        var need = frames
        while (need > 0) {
            val w = t.write(zeros, 0, minOf(need, chunk.toLong()).toInt(), AudioTrack.WRITE_NON_BLOCKING)
            if (w <= 0) break
            framesWritten.addAndGet(w.toLong())
            need -= w
        }
    }

    private fun audioLoop(r: AudioRecord, t: AudioTrack, chunk: Int, rate: Int, isRegulated: Boolean) {
        Process.setThreadPriority(Process.THREAD_PRIORITY_URGENT_AUDIO)
        val chunkNs = chunk * 1_000_000_000L / rate

        var hint: HintSession? = null
        if (config.perfHint) {
            hintStatus = if (Build.VERSION.SDK_INT < 31) "unavailable (needs Android 12+)" else try {
                hint = HintSession.create(appContext, Process.myTid(), chunkNs / 2)
                if (hint != null) "ACTIVE" else "unavailable (device offers no hint session)"
            } catch (e: Throwable) {
                "error: ${e.javaClass.simpleName}"
            }
            PocBus.log("Performance hint (ADPF): $hintStatus")
        } else {
            hintStatus = "off"
        }

        // All buffers are allocated once, outside the loop.
        val inBuf = ShortArray(chunk)
        val outBuf = ShortArray(chunk)
        val zeros = ShortArray(chunk)
        val scratch = ShortArray(chunk)
        val fbuf = FloatArray(chunk)
        val eq = ClarityEq(rate)
        val limiter = SoftLimiter(rate)
        val ts = AudioTimestamp()
        val inv = 1f / 32768f

        var curGain = liveGain
        var eqWasOn = false
        var lastReadEndNs = 0L
        var lastSampleNs = 0L
        var lastUnder = 0
        var warmup = isRegulated
        val warmStartNs = System.nanoTime()
        val minWarmNs = 300_000_000L
        val maxWarmNs = 4_000_000_000L
        val minHeadFrames = max(rate / 10, 4 * chunk).toLong()
        val sampleEveryNs = 100_000_000L
        val backlogLimit = max(8 * chunk, rate / 25).toLong() // at least 40 ms standing backlog before we act
        val limit = 32767

        try {
            while (running) {
                val tReadStart = System.nanoTime()
                val n = r.read(inBuf, 0, chunk, AudioRecord.READ_BLOCKING)
                val t1 = System.nanoTime()
                if (!running) break
                if (n < 0) {
                    readErrors.incrementAndGet()
                    failFromThread("AudioRecord.read returned ${readErrorName(n)}", recoverable = n == AudioRecord.ERROR_DEAD_OBJECT)
                    return
                }
                if (n == 0) continue
                readWaitNs.add(t1 - tReadStart)

                // Loop-period statistics (includes legitimate write blocking, so interpret together with the timing lines).
                if (lastReadEndNs != 0L) {
                    val period = t1 - lastReadEndNs
                    if (period > 2 * chunkNs) latePeriods2x.incrementAndGet()
                    if (period > 4 * chunkNs) {
                        val c = jitterEvents.incrementAndGet()
                        if (c <= 5) PocBus.log("Late loop period: %.1f ms (chunk %.1f ms)".format(period / 1e6, chunkNs / 1e6))
                    }
                    if (period > 8 * chunkNs) latePeriods8x.incrementAndGet()
                }
                lastReadEndNs = t1
                framesRead.addAndGet(n.toLong())

                var peak = 0
                for (i in 0 until n) {
                    val a = abs(inBuf[i].toInt())
                    if (a > peak) peak = a
                }
                peakSincePoll.updateAndGet { if (peak > it) peak else it }
                silentChunks = if (peak == 0) silentChunks + 1 else 0

                // ---- every 100 ms: sample queue/backlog/platform delay, watch underruns, trim stale backlog ----
                if (t1 - lastSampleNs >= sampleEveryNs) {
                    lastSampleNs = t1
                    val q = queuedFrames(t)
                    queueNowFrames = q
                    queueFramesAgg.add(q)
                    val bl = captureBacklogFrames(r, ts, rate)
                    backlogNowFrames = bl
                    if (bl >= 0) backlogFramesAgg.add(bl)
                    val pd = platformDelayMs(t, ts, rate)
                    platformDelayNowMs = pd
                    if (!pd.isNaN()) platformDelayUsAgg.add((pd * 1000).toLong())

                    val u = t.underrunCount
                    if (u > lastUnder) {
                        lastUnder = u
                        PocBus.log("AudioTrack UNDERRUN detected (count=$u, queue was %.1f ms)".format(q * 1000.0 / rate))
                        if (isRegulated) {
                            val step = ((rate * 5 / 1000 + chunk - 1) / chunk) * chunk
                            val nt = minOf(targetFrames + step, capacityFrames - 2 * chunk)
                            if (nt > targetFrames) {
                                targetFrames = nt
                                effectiveBufferFrames = t.setBufferSizeInFrames(nt + 2 * chunk)
                                underrunBumps.incrementAndGet()
                                PocBus.log("Queue target raised to %.1f ms after underrun".format(nt * 1000.0 / rate))
                            }
                        }
                    }
                    if (isRegulated && !warmup && latencyTest == null && bl > backlogLimit) {
                        var toDrop = bl - 2L * chunk
                        var dropped = 0L
                        while (toDrop > 0) {
                            val m = r.read(scratch, 0, minOf(chunk.toLong(), toDrop).toInt(), AudioRecord.READ_NON_BLOCKING)
                            if (m <= 0) break
                            toDrop -= m
                            dropped += m
                            framesRead.addAndGet(m.toLong())
                        }
                        val c = resyncs.incrementAndGet()
                        if (c <= 10) PocBus.log("Input backlog %.1f ms exceeded limit; discarded %.1f ms of stale capture (resync #$c)".format(bl * 1000.0 / rate, dropped * 1000.0 / rate))
                    }
                }

                // ---- warm-up (regulated mode): keep the queue full of SILENCE until the sink is really consuming ----
                if (warmup) {
                    val el = t1 - warmStartNs
                    val head = t.playbackHeadPosition.toLong() and 0xFFFFFFFFL
                    writeSilence(t, zeros, targetFrames - queuedFrames(t), chunk)
                    if ((head >= minHeadFrames && el >= minWarmNs) || el >= maxWarmNs) {
                        var drained = 0L
                        while (drained < rate) {
                            val m = r.read(scratch, 0, chunk, AudioRecord.READ_NON_BLOCKING)
                            if (m <= 0) break
                            drained += m
                            framesRead.addAndGet(m.toLong())
                        }
                        warmupMs = el / 1_000_000
                        warmupTimedOut = head < minHeadFrames
                        warmup = false
                        PocBus.log("Warm-up finished after ${el / 1_000_000} ms (sink played ${head * 1000 / rate} ms)" +
                            (if (warmupTimedOut) " - TIMED OUT, sink never started consuming" else "") +
                            "; discarded %.1f ms of stale capture; queue now %.1f ms".format(drained * 1000.0 / rate, queuedFrames(t) * 1000.0 / rate))
                    }
                    continue
                }

                // ---- queue regulator: ONLY when the queue is nearly empty (an underrun just happened or is imminent),
                // re-prime it with silence up to the target. Normal burst-to-burst dips must NOT trigger this, because
                // inserting silence into a healthy stream would itself create an audible gap. ----
                if (isRegulated) {
                    val q = queuedFrames(t)
                    val low = chunk.toLong()
                    if (q < low) {
                        writeSilence(t, zeros, targetFrames - q, chunk)
                        val c = refills.incrementAndGet()
                        if (c <= 10) PocBus.log("Queue nearly empty (%.1f ms): re-primed with silence to target (re-prime #$c)".format(q * 1000.0 / rate))
                    }
                }

                // ---- processing ----
                val tWork0 = System.nanoTime()
                val lt = latencyTest
                if (lt != null && !lt.isFinished()) {
                    val qMs = queuedFrames(t) * 1000.0 / rate
                    val bl = captureBacklogFrames(r, ts, rate)
                    val blMs = if (bl < 0) Double.NaN else bl * 1000.0 / rate
                    lt.process(inBuf, n, outBuf, qMs, blMs, platformDelayNowMs)
                } else {
                    if (lt != null) {
                        latencySummary = lt.summary()
                        PocBus.log("Latency test finished:\n$latencySummary")
                        lt.shutdown()
                        latencyTest = null
                    }
                    val g1 = liveGain
                    if (g1 == curGain) {
                        val k = inv * g1
                        for (i in 0 until n) fbuf[i] = inBuf[i] * k
                    } else {
                        // smooth gain change across the chunk (no zipper noise / jumps)
                        val step = (g1 - curGain) / n
                        var g = curGain
                        for (i in 0 until n) {
                            g += step
                            fbuf[i] = inBuf[i] * inv * g
                        }
                        curGain = g1
                    }
                    val eqOn = liveClarityEq
                    if (eqOn) {
                        if (!eqWasOn) eq.reset()
                        eq.process(fbuf, n)
                    }
                    eqWasOn = eqOn
                    limiter.process(fbuf, n)
                    for (i in 0 until n) {
                        val v = (fbuf[i] * 32767f).toInt()
                        outBuf[i] = (if (v > limit) limit else if (v < -limit) -limit else v).toShort()
                    }
                }
                val tW0 = System.nanoTime()
                val work = tW0 - t1
                dspNs.add(tW0 - tWork0)
                if (work > 1_000_000L) workSpikes.incrementAndGet()

                val w = t.write(outBuf, 0, n, AudioTrack.WRITE_BLOCKING)
                writeNs.add(System.nanoTime() - tW0)
                if (w < 0) {
                    failFromThread("AudioTrack.write returned ${writeErrorName(w)}", recoverable = w == AudioTrack.ERROR_DEAD_OBJECT)
                    return
                }
                framesWritten.addAndGet(w.toLong())

                val h = hint
                if (h != null) {
                    try {
                        h.report(work)
                    } catch (e: Throwable) {
                        hint = null
                        hintStatus = "error while reporting: ${e.javaClass.simpleName}"
                    }
                }
            }
        } finally {
            try { hint?.close() } catch (_: Throwable) {}
        }
    }

    private fun sourceName(src: Int) = when (src) {
        MediaRecorder.AudioSource.MIC -> "MIC"
        MediaRecorder.AudioSource.VOICE_RECOGNITION -> "VOICE_RECOGNITION"
        MediaRecorder.AudioSource.UNPROCESSED -> "UNPROCESSED"
        MediaRecorder.AudioSource.VOICE_PERFORMANCE -> "VOICE_PERFORMANCE"
        MediaRecorder.AudioSource.CAMCORDER -> "CAMCORDER"
        MediaRecorder.AudioSource.VOICE_COMMUNICATION -> "VOICE_COMMUNICATION"
        else -> "source $src"
    }

    private fun perfModeName(t: AudioTrack) = try {
        when (t.performanceMode) {
            AudioTrack.PERFORMANCE_MODE_LOW_LATENCY -> "LOW_LATENCY"
            AudioTrack.PERFORMANCE_MODE_POWER_SAVING -> "POWER_SAVING"
            AudioTrack.PERFORMANCE_MODE_NONE -> "NONE (low-latency path NOT granted)"
            else -> "mode ${t.performanceMode}"
        }
    } catch (e: Throwable) { "unknown" }

    private fun recordingConfigLine(r: AudioRecord): String = try {
        val c = r.activeRecordingConfiguration
        if (c == null) "not reported" else
            "source=${sourceName(c.clientAudioSource)}, silenced-by-OS=${c.isClientSilenced}, device format ${c.format.sampleRate} Hz"
    } catch (e: Throwable) { "unavailable (${e.javaClass.simpleName})" }

    private fun failFromThread(msg: String, recoverable: Boolean) {
        PocBus.log("AUDIO ERROR: $msg")
        main.post {
            if (!running && record == null) return@post
            if (recoverable && restartAttempts < 3 && armed) {
                restartAttempts++
                teardownPipeline(abandonFocus = false)
                resumeAutomatically = true
                setState(State.INTERRUPTED, "$msg - audio server/device went away. Restart attempt $restartAttempts/3 ...")
                main.postDelayed(restartRunnable, 1000)
            } else {
                fatal(msg)
            }
        }
    }

    private fun readErrorName(c: Int) = when (c) {
        AudioRecord.ERROR_INVALID_OPERATION -> "ERROR_INVALID_OPERATION"
        AudioRecord.ERROR_BAD_VALUE -> "ERROR_BAD_VALUE"
        AudioRecord.ERROR_DEAD_OBJECT -> "ERROR_DEAD_OBJECT"
        else -> "ERROR($c)"
    }

    private fun writeErrorName(c: Int) = when (c) {
        AudioTrack.ERROR_INVALID_OPERATION -> "ERROR_INVALID_OPERATION"
        AudioTrack.ERROR_BAD_VALUE -> "ERROR_BAD_VALUE"
        AudioTrack.ERROR_DEAD_OBJECT -> "ERROR_DEAD_OBJECT"
        else -> "ERROR($c)"
    }

    // ------------------------------------------------------------------------------------------
    // Audio focus, device and "becoming noisy" events
    // ------------------------------------------------------------------------------------------

    private val restartRunnable = Runnable {
        if (armed && record == null && resumeAutomatically) {
            log("Auto-resume attempt")
            startPipeline()
        }
    }

    private val focusListener = AudioManager.OnAudioFocusChangeListener { change ->
        when (change) {
            AudioManager.AUDIOFOCUS_GAIN -> {
                hasFocus = true
                log("Audio focus GAINED")
                if (armed && record == null && resumeAutomatically) startPipeline()
            }
            AudioManager.AUDIOFOCUS_LOSS_TRANSIENT -> {
                hasFocus = false
                log("Audio focus LOST (transient) - e.g. phone call or another app")
                if (armed && record != null) {
                    teardownPipeline(abandonFocus = false)
                    resumeAutomatically = true
                    setState(State.INTERRUPTED, "Audio focus lost temporarily (call or other app). Audio stopped; will resume when focus returns.")
                }
            }
            AudioManager.AUDIOFOCUS_LOSS -> {
                hasFocus = false
                log("Audio focus LOST (permanent)")
                if (armed) {
                    teardownPipeline(abandonFocus = true)
                    resumeAutomatically = false
                    setState(State.INTERRUPTED, "Audio focus lost permanently (another app took over). Press Start to resume.")
                }
            }
            AudioManager.AUDIOFOCUS_LOSS_TRANSIENT_CAN_DUCK ->
                log("Audio focus: other app asked us to duck - ignored (passthrough continues)")
            else -> log("Audio focus change: $change")
        }
    }

    private fun requestFocus(): FocusResult {
        if (hasFocus) return FocusResult.GRANTED
        val req = focusRequest ?: AudioFocusRequest.Builder(AudioManager.AUDIOFOCUS_GAIN)
            .setAudioAttributes(attrs)
            .setAcceptsDelayedFocusGain(true)
            .setOnAudioFocusChangeListener(focusListener, main)
            .build()
            .also { focusRequest = it }
        return when (am.requestAudioFocus(req)) {
            AudioManager.AUDIOFOCUS_REQUEST_GRANTED -> { hasFocus = true; FocusResult.GRANTED }
            AudioManager.AUDIOFOCUS_REQUEST_DELAYED -> FocusResult.DELAYED
            else -> FocusResult.FAILED
        }
    }

    private fun abandonFocusNow() {
        focusRequest?.let { am.abandonAudioFocusRequest(it) }
        focusRequest = null
        hasFocus = false
    }

    private val deviceCallback = object : AudioDeviceCallback() {
        override fun onAudioDevicesAdded(addedDevices: Array<out AudioDeviceInfo>) {
            addedDevices.forEach { log("Device ADDED  : ${if (it.isSink) "OUT" else "IN "} ${DeviceUtils.describe(it)}") }
            if (armed && record == null && resumeAutomatically &&
                addedDevices.any { it.isSink && DeviceUtils.isOutputCandidate(it) }
            ) {
                main.removeCallbacks(restartRunnable)
                main.postDelayed(restartRunnable, 1000) // let Android finish switching routes
            }
        }

        override fun onAudioDevicesRemoved(removedDevices: Array<out AudioDeviceInfo>) {
            removedDevices.forEach { log("Device REMOVED: ${if (it.isSink) "OUT" else "IN "} ${DeviceUtils.describe(it)}") }
            val out = outputDevice
            if (record != null && out != null && removedDevices.any { it.id == out.id }) {
                pauseForDevice("Output device ${DeviceUtils.describe(out)} disconnected")
            }
            val inp = inputDevice
            if (record != null && inp != null && removedDevices.any { it.id == inp.id }) {
                pauseForDevice("Input device ${DeviceUtils.describe(inp)} disappeared")
            }
        }
    }

    private val noisyReceiver = object : BroadcastReceiver() {
        override fun onReceive(c: Context?, intent: Intent?) {
            if (intent?.action == AudioManager.ACTION_AUDIO_BECOMING_NOISY) {
                log("ACTION_AUDIO_BECOMING_NOISY received")
                if (record != null) pauseForDevice("Android signalled that output is about to move to the phone speaker")
            }
        }
    }

    private fun registerSystemListeners() {
        if (listenersRegistered) return
        am.registerAudioDeviceCallback(deviceCallback, main)
        val f = IntentFilter(AudioManager.ACTION_AUDIO_BECOMING_NOISY)
        if (Build.VERSION.SDK_INT >= 33) {
            appContext.registerReceiver(noisyReceiver, f, Context.RECEIVER_NOT_EXPORTED)
        } else {
            appContext.registerReceiver(noisyReceiver, f)
        }
        listenersRegistered = true
    }

    private fun unregisterSystemListeners() {
        if (!listenersRegistered) return
        try { am.unregisterAudioDeviceCallback(deviceCallback) } catch (_: Exception) {}
        try { appContext.unregisterReceiver(noisyReceiver) } catch (_: Exception) {}
        listenersRegistered = false
    }

    // ------------------------------------------------------------------------------------------
    // State + reporting
    // ------------------------------------------------------------------------------------------

    private fun setState(s: State, msg: String) {
        state = s
        message = msg
        log("STATE $s: $msg")
        stateListener?.invoke(s, msg)
    }

    private fun log(msg: String) = PocBus.log(msg)

    /** Multi-line, human-readable status. Safe to call from the main thread at any time. */
    fun report(): String {
        val rate = sampleRate
        val chunk = chunkFrames
        val t = track
        val r = record
        fun ms(frames: Double) = frames * 1000.0 / maxOf(rate, 1)
        fun fmt(v: Double) = if (v.isNaN()) "n/a" else "%.1f".format(v)
        return buildString {
            val chunkMs = ms(chunk.toDouble())
            val silentMs = silentChunks * chunkMs
            val verified = state == State.RUNNING && inputVerdict.startsWith("VERIFIED") && outputVerdict.startsWith("VERIFIED")
            val headline = when {
                verified && warmupMs < 0 && regulated -> "WARMING UP - routes verified, sink starting"
                verified && silentMs < 2000 -> "ACTIVE - input and output routes VERIFIED by Android"
                state == State.RUNNING -> "RUNNING - NOT fully verified (see route lines / silence warning)"
                else -> state.name
            }
            appendLine("STATUS : $headline")
            appendLine("Detail : $message")
            appendLine("Armed  : $armed   pipeline starts this session: $pipelineStarts")
            if (r != null && t != null && rate > 0) {
                appendLine("Config : $configSummary")
                appendLine("         live gain ${liveGain}x, clarity EQ ${if (liveClarityEq) "ON" else "OFF"}, limiter on (peak ${"%.2f".format(0.89)} FS)")
                appendLine("Format : $rate Hz mono PCM16, chunk $chunk frames = %.1f ms".format(chunkMs))
                appendLine("Buffers: record %d fr (%.1f ms) | track capacity %d fr, EFFECTIVE %d fr (%.1f ms) | perf mode: %s".format(
                    r.bufferSizeInFrames, ms(r.bufferSizeInFrames.toDouble()), t.bufferCapacityInFrames,
                    t.bufferSizeInFrames, ms(t.bufferSizeInFrames.toDouble()), perfModeName(t)))
                appendLine("Input  route: $inputVerdict")
                appendLine("Output route: $outputVerdict")
                appendLine("Recording config (Android): ${recordingConfigLine(r)}")
                appendLine()
                appendLine("--- App-side buffering (live; NOT end-to-end) ---")
                val under = try { t.underrunCount } catch (_: Exception) { -1 }
                val qNow = queuedFrames(t).toDouble()
                appendLine("Capture chunk            : %.1f ms".format(chunkMs))
                appendLine("Capture backlog (platform): now %s ms | avg %s | max %s".format(
                    if (backlogNowFrames < 0) "n/a" else fmt(ms(backlogNowFrames.toDouble())),
                    fmt(ms(backlogFramesAgg.avg())), if (backlogFramesAgg.count() == 0L) "n/a" else fmt(ms(backlogFramesAgg.max().toDouble()))))
                appendLine("Output queue (AudioTrack): now %.1f ms | avg %s | max %s%s".format(
                    ms(qNow), fmt(ms(queueFramesAgg.avg())), fmt(ms(queueFramesAgg.max().toDouble())),
                    if (regulated) " | target %.1f ms".format(ms(targetFrames.toDouble())) else " (legacy, unregulated)"))
                appendLine("Platform-reported output delay (timestamp, may be inexact): now %s ms | avg %s".format(
                    fmt(platformDelayNowMs), fmt(platformDelayUsAgg.avg() / 1000.0)))
                appendLine("App-side subtotal (chunk + backlog avg + queue avg) = %s ms   <- NOT the end-to-end latency".format(
                    fmt(chunkMs + (if (backlogFramesAgg.count() == 0L) 0.0 else ms(backlogFramesAgg.avg())) + ms(queueFramesAgg.avg()))))
                appendLine()
                appendLine("--- Stability / scheduling ---")
                appendLine("AudioTrack underruns: $under   read errors: ${readErrors.get()}   queue re-primes: ${refills.get()}   target raises: ${underrunBumps.get()}   backlog resyncs: ${resyncs.get()}")
                appendLine("Warm-up: ${if (!regulated) "n/a (legacy)" else if (warmupMs < 0) "in progress" else "$warmupMs ms" + (if (warmupTimedOut) " (TIMED OUT)" else "")}")
                appendLine("Read wait   avg %s ms, max %.1f ms (blocking until mic data arrives; ~chunk length is normal)".format(fmt(readWaitNs.avg() / 1e6), readWaitNs.max() / 1e6))
                appendLine("Write block avg %s ms, max %.1f ms (long values = output sink back-pressure)".format(fmt(writeNs.avg() / 1e6), writeNs.max() / 1e6))
                appendLine("Processing   avg %s us, max %.0f us per chunk (deadline %.0f us)".format(fmt(dspNs.avg() / 1e3), dspNs.max() / 1e3, chunkMs * 1000))
                appendLine("Non-blocking work > 1 ms: ${workSpikes.get()} times (thread descheduled or slow)")
                appendLine("Loop period > 2x / 4x / 8x chunk: ${latePeriods2x.get()} / ${jitterEvents.get()} / ${latePeriods8x.get()}  (includes legitimate write blocking)")
                appendLine("Performance hint (ADPF): $hintStatus")
                val peak = peakSincePoll.getAndSet(0)
                if (peak > 0) lastPeakReported = peak
                appendLine("Input level (peak since last refresh): %d%%".format(peak * 100 / 32767))
                appendLine("Frames read/written: ${framesRead.get()} / ${framesWritten.get()}")
                if (silentMs > 2000) appendLine("WARNING: input has been digital silence for %.0f s - Android may be blocking the microphone (background restriction, call, privacy toggle, other app)".format(silentMs / 1000))
                appendLine("Clarity EQ design (analytic): ${clarityDescription}")
            } else {
                appendLine("(no active pipeline)")
            }
            appendLine()
            appendLine("--- Loop-back latency (end-to-end estimate) ---")
            append(latencySummary)
        }
    }
}
