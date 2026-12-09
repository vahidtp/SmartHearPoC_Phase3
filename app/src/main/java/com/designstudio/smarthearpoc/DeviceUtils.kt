package com.designstudio.smarthearpoc

import android.content.Context
import android.content.pm.PackageManager
import android.media.AudioDeviceInfo
import android.media.AudioManager
import android.os.Build

object DeviceUtils {

    fun typeName(type: Int): String = when (type) {
        AudioDeviceInfo.TYPE_BUILTIN_MIC -> "BUILTIN_MIC"
        AudioDeviceInfo.TYPE_BUILTIN_SPEAKER -> "BUILTIN_SPEAKER"
        AudioDeviceInfo.TYPE_BUILTIN_EARPIECE -> "BUILTIN_EARPIECE"
        AudioDeviceInfo.TYPE_BLUETOOTH_A2DP -> "BLUETOOTH_A2DP"
        AudioDeviceInfo.TYPE_BLUETOOTH_SCO -> "BLUETOOTH_SCO(call/HFP)"
        AudioDeviceInfo.TYPE_BLE_HEADSET -> "BLE_HEADSET(LE Audio)"
        AudioDeviceInfo.TYPE_BLE_SPEAKER -> "BLE_SPEAKER(LE Audio)"
        AudioDeviceInfo.TYPE_BLE_BROADCAST -> "BLE_BROADCAST"
        AudioDeviceInfo.TYPE_HEARING_AID -> "HEARING_AID"
        AudioDeviceInfo.TYPE_WIRED_HEADSET -> "WIRED_HEADSET"
        AudioDeviceInfo.TYPE_WIRED_HEADPHONES -> "WIRED_HEADPHONES"
        AudioDeviceInfo.TYPE_USB_HEADSET -> "USB_HEADSET"
        AudioDeviceInfo.TYPE_USB_DEVICE -> "USB_DEVICE"
        AudioDeviceInfo.TYPE_TELEPHONY -> "TELEPHONY"
        AudioDeviceInfo.TYPE_HDMI -> "HDMI"
        AudioDeviceInfo.TYPE_REMOTE_SUBMIX -> "REMOTE_SUBMIX"
        else -> "TYPE_$type"
    }

    fun describe(d: AudioDeviceInfo?): String =
        if (d == null) "none" else "${d.productName} [${typeName(d.type)}, id=${d.id}]"

    fun isBuiltInMic(d: AudioDeviceInfo) = d.isSource && d.type == AudioDeviceInfo.TYPE_BUILTIN_MIC

    /** Bluetooth devices usable for MEDIA (stereo) playback. SCO is a call route and is excluded on purpose. */
    fun isBluetoothMediaOutput(d: AudioDeviceInfo): Boolean = d.isSink && when (d.type) {
        AudioDeviceInfo.TYPE_BLUETOOTH_A2DP,
        AudioDeviceInfo.TYPE_BLE_HEADSET,
        AudioDeviceInfo.TYPE_BLE_SPEAKER,
        AudioDeviceInfo.TYPE_BLE_BROADCAST,
        AudioDeviceInfo.TYPE_HEARING_AID -> true
        else -> false
    }

    fun isWiredOutput(d: AudioDeviceInfo): Boolean = d.isSink && when (d.type) {
        AudioDeviceInfo.TYPE_WIRED_HEADSET,
        AudioDeviceInfo.TYPE_WIRED_HEADPHONES,
        AudioDeviceInfo.TYPE_USB_HEADSET -> true
        else -> false
    }

    /**
     * Picks the output device. The phone speaker / earpiece are NEVER candidates:
     * mic + speaker would cause acoustic feedback (howling).
     */
    fun pickOutput(am: AudioManager, requireBluetooth: Boolean): AudioDeviceInfo? {
        val outs = am.getDevices(AudioManager.GET_DEVICES_OUTPUTS)
        outs.firstOrNull { isBluetoothMediaOutput(it) }?.let { return it }
        if (!requireBluetooth) outs.firstOrNull { isWiredOutput(it) }?.let { return it }
        return null
    }

    fun isOutputCandidate(d: AudioDeviceInfo) = isBluetoothMediaOutput(d) || isWiredOutput(d)

    fun environmentReport(ctx: Context): String {
        val am = ctx.getSystemService(Context.AUDIO_SERVICE) as AudioManager
        val pm = ctx.packageManager
        return buildString {
            appendLine("Device : ${Build.MANUFACTURER} ${Build.MODEL} (${Build.DEVICE})")
            appendLine("Android: ${Build.VERSION.RELEASE} (API ${Build.VERSION.SDK_INT}), patch ${Build.VERSION.SECURITY_PATCH}")
            appendLine("FEATURE_AUDIO_LOW_LATENCY: ${pm.hasSystemFeature(PackageManager.FEATURE_AUDIO_LOW_LATENCY)}")
            appendLine("FEATURE_AUDIO_PRO        : ${pm.hasSystemFeature(PackageManager.FEATURE_AUDIO_PRO)}")
            appendLine("Native output sample rate : ${am.getProperty(AudioManager.PROPERTY_OUTPUT_SAMPLE_RATE)} Hz")
            appendLine("Native frames per buffer  : ${am.getProperty(AudioManager.PROPERTY_OUTPUT_FRAMES_PER_BUFFER)}")
            appendLine("UNPROCESSED source support: ${am.getProperty(AudioManager.PROPERTY_SUPPORT_AUDIO_SOURCE_UNPROCESSED)}")
            appendLine("Platform effects available (not used by this app): NoiseSuppressor=${android.media.audiofx.NoiseSuppressor.isAvailable()}, " +
                "AEC=${android.media.audiofx.AcousticEchoCanceler.isAvailable()}, AGC=${android.media.audiofx.AutomaticGainControl.isAvailable()}")
        }
    }
}
