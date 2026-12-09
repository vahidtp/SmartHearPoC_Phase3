package com.designstudio.smarthearpoc

import android.util.Log
import java.text.SimpleDateFormat
import java.util.ArrayDeque
import java.util.Date
import java.util.Locale

/**
 * Process-wide holder for the single AudioEngine instance and a bounded text log.
 * The service owns the engine; the activity only observes it (polling), so the audio keeps
 * running when the activity is paused or destroyed.
 * The log never contains audio samples - only events, device names and numbers.
 */
object PocBus {
    @Volatile
    var engine: AudioEngine? = null

    /** Settings chosen in the activity for the next Start (same process, so no intent extras needed). */
    @Volatile
    var pendingConfig: AudioEngine.Config = AudioEngine.Config()

    private val lines = ArrayDeque<String>()
    private val fmt = SimpleDateFormat("HH:mm:ss.SSS", Locale.US)

    @Synchronized
    fun log(msg: String) {
        Log.i("SmartHearPoC", msg)
        lines.addLast("${fmt.format(Date())}  $msg")
        while (lines.size > 400) lines.removeFirst()
    }

    @Synchronized
    fun logText(): String = lines.joinToString("\n")

    @Synchronized
    fun clear() = lines.clear()
}
