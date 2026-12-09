package com.designstudio.smarthearpoc

import android.Manifest
import android.app.Activity
import android.bluetooth.BluetoothAdapter
import android.bluetooth.BluetoothManager
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.Typeface
import android.media.AudioManager
import android.media.MediaRecorder
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.provider.Settings
import android.view.View
import android.view.WindowManager
import android.widget.AdapterView
import android.widget.ArrayAdapter
import android.widget.Button
import android.widget.CheckBox
import android.widget.LinearLayout
import android.widget.RadioButton
import android.widget.RadioGroup
import android.widget.ScrollView
import android.widget.Spinner
import android.widget.TextView

/**
 * Test harness UI only. It never touches AudioRecord/AudioTrack itself: it sends intents to PocService and
 * polls PocBus.engine for status twice a second. Gain and Clarity EQ can be changed live for A/B listening;
 * the other settings apply on the next Start.
 */
class MainActivity : Activity() {

    private companion object {
        const val REQ_PERMS = 100
        const val PREFS = "poc_settings"
    }

    private val handler = Handler(Looper.getMainLooper())
    private val refresher = object : Runnable {
        override fun run() {
            refresh()
            handler.postDelayed(this, 500)
        }
    }

    private lateinit var statusView: TextView
    private lateinit var logView: TextView
    private lateinit var btOnly: RadioButton
    private lateinit var btOrWired: RadioButton
    private lateinit var gainSpinner: Spinner
    private lateinit var sourceSpinner: Spinner
    private lateinit var chunkSpinner: Spinner
    private lateinit var bufferSpinner: Spinner
    private lateinit var trialsSpinner: Spinner
    private lateinit var hintCheck: CheckBox
    private lateinit var eqCheck: CheckBox
    private var restoring = true

    private val gains = floatArrayOf(1f, 2f, 4f, 8f)
    private val sources = intArrayOf(
        MediaRecorder.AudioSource.MIC,
        MediaRecorder.AudioSource.VOICE_PERFORMANCE,
        MediaRecorder.AudioSource.UNPROCESSED,
        MediaRecorder.AudioSource.VOICE_RECOGNITION
    )
    private val chunkMults = intArrayOf(1, 2, 4)
    private val outputTargets = intArrayOf(0, 30, 50, 80, 120)
    private val trialCounts = intArrayOf(10, 20, 50)

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON) // only while this screen is visible
        setContentView(buildUi())
        restoreSettings()
        restoring = false
    }

    override fun onStart() {
        super.onStart()
        handler.post(refresher)
    }

    override fun onStop() {
        handler.removeCallbacks(refresher)
        super.onStop() // NOTE: the audio service is intentionally NOT stopped here
    }

    // ------------------------------------------------------------------ UI construction

    private fun dp(v: Int) = (v * resources.displayMetrics.density).toInt()

    private fun label(text: String, bold: Boolean = false) = TextView(this).apply {
        this.text = text
        textSize = 13f
        if (bold) setTypeface(typeface, Typeface.BOLD)
        setPadding(0, dp(10), 0, dp(2))
    }

    private fun button(text: String, onClick: () -> Unit) = Button(this).apply {
        this.text = text
        isAllCaps = false
        setOnClickListener { onClick() }
    }

    private fun row(vararg views: View) = LinearLayout(this).apply {
        orientation = LinearLayout.HORIZONTAL
        views.forEach { v ->
            addView(v, LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f))
        }
    }

    private fun spinner(items: List<String>, default: Int = 0, onChange: (Int) -> Unit = {}) = Spinner(this).apply {
        adapter = ArrayAdapter(this@MainActivity, android.R.layout.simple_spinner_item, items).also {
            it.setDropDownViewResource(android.R.layout.simple_spinner_dropdown_item)
        }
        setSelection(default)
        onItemSelectedListener = object : AdapterView.OnItemSelectedListener {
            override fun onItemSelected(parent: AdapterView<*>?, view: View?, position: Int, id: Long) {
                if (!restoring) onChange(position)
            }
            override fun onNothingSelected(parent: AdapterView<*>?) {}
        }
    }

    private fun buildUi(): View {
        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(14), dp(14), dp(14), dp(24))
        }

        root.addView(TextView(this).apply {
            text = "SmartHear - Audio PoC (Phase 3)"
            textSize = 20f
            setTypeface(typeface, Typeface.BOLD)
        })
        root.addView(TextView(this).apply {
            text = "Phone microphone -> Bluetooth earbuds. Test tool only; no recording, no network.\n" +
                "SAFETY: start with earbud volume LOW. Do not wear the earbuds during the latency test " +
                "(it plays loud chirps). Keep earbuds away from the phone mic during normal use (feedback)."
            textSize = 12f
        })

        root.addView(label("Output policy", bold = true))
        val group = RadioGroup(this).apply { orientation = RadioGroup.VERTICAL }
        btOnly = RadioButton(this).apply { text = "Bluetooth only (default)"; id = View.generateViewId() }
        btOrWired = RadioButton(this).apply { text = "Bluetooth, else wired/USB headset (baseline test)"; id = View.generateViewId() }
        group.addView(btOnly)
        group.addView(btOrWired)
        group.check(btOnly.id)
        root.addView(group)

        root.addView(label("Input source (applies on next Start)", bold = true))
        sourceSpinner = spinner(listOf("MIC (Phase 2 default)", "VOICE_PERFORMANCE (live monitoring)", "UNPROCESSED (raw, quiet)", "VOICE_RECOGNITION"))
        root.addView(sourceSpinner)

        root.addView(label("Chunk size = native burst x (next Start)", bold = true))
        chunkSpinner = spinner(listOf("1x (lowest latency)", "2x", "4x (fewest wake-ups)"))
        root.addView(chunkSpinner)

        root.addView(label("Output buffering (next Start)", bold = true))
        bufferSpinner = spinner(listOf(
            "Legacy Phase 2 (AudioTrack min x2, unregulated)",
            "Regulated queue 30 ms",
            "Regulated queue 50 ms",
            "Regulated queue 80 ms",
            "Regulated queue 120 ms"
        ), default = 0)
        root.addView(bufferSpinner)

        hintCheck = CheckBox(this).apply { text = "Performance hint (ADPF, Android 12+) - experiment" }
        root.addView(hintCheck)

        root.addView(label("Digital gain (LIVE; peak limiter always on)", bold = true))
        gainSpinner = spinner(listOf("1x (default)", "2x", "4x", "8x (quiet rooms only)")) { idx ->
            PocBus.engine?.setGain(gains[idx])
        }
        root.addView(gainSpinner)

        eqCheck = CheckBox(this).apply {
            text = "Clarity EQ (LIVE): low cut 120 Hz + 4 dB presence at 2.8 kHz - experiment"
            setOnCheckedChangeListener { _, checked -> if (!restoring) PocBus.engine?.setClarityEq(checked) }
        }
        root.addView(eqCheck)

        root.addView(label("Latency test: number of chirps", bold = true))
        trialsSpinner = spinner(listOf("10 (about 25 s)", "20 (about 45 s, default)", "50 (about 2 min)"), default = 1)
        root.addView(trialsSpinner)

        root.addView(row(
            button("Start") { onStartClicked() },
            button("Stop") { sendAction(PocService.ACTION_STOP) }
        ))
        root.addView(row(
            button("Measure latency") { measureLatency() },
            button("Share report") { shareReport() }
        ))
        root.addView(row(
            button("DSP self-test") { runSelfTest() },
            button("Clear log") { PocBus.clear() }
        ))
        root.addView(row(button("App settings") { openAppSettings() }))

        root.addView(label("Live status", bold = true))
        statusView = TextView(this).apply {
            typeface = Typeface.MONOSPACE
            textSize = 11f
            setTextIsSelectable(true)
        }
        root.addView(statusView)

        root.addView(label("Event log (newest at bottom)", bold = true))
        logView = TextView(this).apply {
            typeface = Typeface.MONOSPACE
            textSize = 10f
            setTextIsSelectable(true)
        }
        root.addView(logView)

        return ScrollView(this).apply { addView(root) }
    }

    // ------------------------------------------------------------------ settings persistence

    private fun saveSettings() {
        getSharedPreferences(PREFS, MODE_PRIVATE).edit()
            .putBoolean("btOnly", btOnly.isChecked)
            .putInt("source", sourceSpinner.selectedItemPosition)
            .putInt("chunk", chunkSpinner.selectedItemPosition)
            .putInt("buffer", bufferSpinner.selectedItemPosition)
            .putInt("gain", gainSpinner.selectedItemPosition)
            .putInt("trials", trialsSpinner.selectedItemPosition)
            .putBoolean("hint", hintCheck.isChecked)
            .putBoolean("eq", eqCheck.isChecked)
            .apply()
    }

    private fun restoreSettings() {
        val p = getSharedPreferences(PREFS, MODE_PRIVATE)
        if (p.getBoolean("btOnly", true)) btOnly.isChecked = true else btOrWired.isChecked = true
        sourceSpinner.setSelection(p.getInt("source", 0))
        chunkSpinner.setSelection(p.getInt("chunk", 0))
        bufferSpinner.setSelection(p.getInt("buffer", 0))
        gainSpinner.setSelection(p.getInt("gain", 0))
        trialsSpinner.setSelection(p.getInt("trials", 1))
        hintCheck.isChecked = p.getBoolean("hint", false)
        eqCheck.isChecked = p.getBoolean("eq", false)
    }

    private fun currentConfig() = AudioEngine.Config(
        requireBluetooth = btOnly.isChecked,
        gain = gains[gainSpinner.selectedItemPosition],
        audioSource = sources[sourceSpinner.selectedItemPosition],
        chunkMultiplier = chunkMults[chunkSpinner.selectedItemPosition],
        outputTargetMs = outputTargets[bufferSpinner.selectedItemPosition],
        legacyBufferMultiplier = 2,
        perfHint = hintCheck.isChecked,
        clarityEq = eqCheck.isChecked
    )

    // ------------------------------------------------------------------ actions

    private fun hasMic() = checkSelfPermission(Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED

    private fun onStartClicked() {
        val missing = ArrayList<String>()
        if (!hasMic()) missing.add(Manifest.permission.RECORD_AUDIO)
        if (Build.VERSION.SDK_INT >= 33 &&
            checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED
        ) missing.add(Manifest.permission.POST_NOTIFICATIONS)

        if (missing.isNotEmpty()) {
            PocBus.log("Requesting permissions: ${missing.joinToString { it.substringAfterLast('.') }}")
            requestPermissions(missing.toTypedArray(), REQ_PERMS)
        } else {
            beginStart()
        }
    }

    override fun onRequestPermissionsResult(requestCode: Int, permissions: Array<out String>, grantResults: IntArray) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults)
        if (requestCode != REQ_PERMS) return
        permissions.indices.forEach { i ->
            PocBus.log("Permission ${permissions[i].substringAfterLast('.')}: " +
                if (grantResults[i] == PackageManager.PERMISSION_GRANTED) "GRANTED" else "DENIED")
        }
        if (hasMic()) {
            beginStart()
        } else {
            val permanent = !shouldShowRequestPermissionRationale(Manifest.permission.RECORD_AUDIO)
            PocBus.log("Microphone permission denied" +
                if (permanent) " (permanently - use 'App settings' to enable it)" else " - press Start to ask again")
        }
    }

    private fun beginStart() {
        saveSettings()
        PocBus.pendingConfig = currentConfig()
        try {
            startForegroundService(Intent(this, PocService::class.java).setAction(PocService.ACTION_START))
        } catch (e: Exception) {
            PocBus.log("startForegroundService failed: ${e.javaClass.simpleName}: ${e.message}")
        }
    }

    private fun sendAction(action: String, extra: (Intent) -> Unit = {}) {
        try {
            startService(Intent(this, PocService::class.java).setAction(action).also(extra))
        } catch (e: Exception) {
            PocBus.log("Could not send $action: ${e.javaClass.simpleName}: ${e.message}")
        }
    }

    private fun measureLatency() {
        saveSettings()
        sendAction(PocService.ACTION_MEASURE) { it.putExtra(PocService.EXTRA_TRIALS, trialCounts[trialsSpinner.selectedItemPosition]) }
    }

    private fun runSelfTest() {
        PocBus.log("DSP self-test started (synthetic signals, runs in the background)...")
        Thread({
            val text = try { SelfTest.format(SelfTest.runAll()) } catch (e: Throwable) { "self-test crashed: $e" }
            PocBus.log("DSP self-test result on this phone:\n$text")
        }, "SmartHearPoC-selftest").start()
    }

    private fun openAppSettings() {
        startActivity(Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, Uri.parse("package:$packageName")))
    }

    private fun shareReport() {
        val text = "SmartHear PoC report (Phase 3)\n\n" + DeviceUtils.environmentReport(this) + "\n" +
            buildStatus() + "\n--- LOG ---\n" + PocBus.logText()
        val send = Intent(Intent.ACTION_SEND).setType("text/plain").putExtra(Intent.EXTRA_TEXT, text)
        startActivity(Intent.createChooser(send, "Share PoC report"))
    }

    // ------------------------------------------------------------------ status

    private fun refresh() {
        statusView.text = buildStatus()
        logView.text = PocBus.logText()
    }

    private fun buildStatus(): String {
        val am = getSystemService(Context.AUDIO_SERVICE) as AudioManager
        return buildString {
            val version = try { packageManager.getPackageInfo(packageName, 0).versionName } catch (e: Exception) { "?" }
            appendLine("App version: $version")
            append(DeviceUtils.environmentReport(this@MainActivity))
            appendLine()
            appendLine("RECORD_AUDIO granted: ${hasMic()}")
            if (Build.VERSION.SDK_INT >= 33) {
                appendLine("POST_NOTIFICATIONS granted: ${checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) == PackageManager.PERMISSION_GRANTED}")
            }
            val adapter: BluetoothAdapter? = getSystemService(BluetoothManager::class.java)?.adapter
            appendLine("Bluetooth adapter: " + when {
                adapter == null -> "not available"
                adapter.isEnabled -> "ON"
                else -> "OFF"
            })
            appendLine("AudioManager mode: " + when (am.mode) {
                AudioManager.MODE_NORMAL -> "NORMAL"
                AudioManager.MODE_RINGTONE -> "RINGTONE"
                AudioManager.MODE_IN_CALL -> "IN_CALL"
                AudioManager.MODE_IN_COMMUNICATION -> "IN_COMMUNICATION"
                else -> "mode ${am.mode}"
            })
            appendLine()
            appendLine("Input devices (from AudioManager):")
            am.getDevices(AudioManager.GET_DEVICES_INPUTS).forEach { appendLine("  ${DeviceUtils.describe(it)}") }
            appendLine("Output devices (from AudioManager):")
            am.getDevices(AudioManager.GET_DEVICES_OUTPUTS).forEach {
                val tag = when {
                    DeviceUtils.isBluetoothMediaOutput(it) -> "  <- Bluetooth media output"
                    DeviceUtils.isWiredOutput(it) -> "  <- wired output"
                    else -> ""
                }
                appendLine("  ${DeviceUtils.describe(it)}$tag")
            }
            appendLine()
            val e = PocBus.engine
            if (e == null) appendLine("Engine: not created yet") else append(e.report())
        }
    }
}
