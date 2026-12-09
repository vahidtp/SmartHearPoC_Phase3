package com.designstudio.smarthearpoc

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Intent
import android.content.pm.ServiceInfo
import android.graphics.drawable.Icon
import android.os.Build
import android.os.IBinder

/**
 * Foreground service (type "microphone") that owns the AudioEngine, so capture/playback survive the
 * activity being paused, destroyed or the screen turning off.
 *
 *  - START_NOT_STICKY: Android will NOT restart this service after a force-stop or process death.
 *  - The engine is only started by an explicit ACTION_START from the visible activity.
 *  - ACTION_STOP (button or notification action) releases all audio resources and removes the notification.
 */
class PocService : Service() {

    companion object {
        const val ACTION_START = "com.designstudio.smarthearpoc.START"
        const val ACTION_STOP = "com.designstudio.smarthearpoc.STOP"
        const val ACTION_MEASURE = "com.designstudio.smarthearpoc.MEASURE"
        const val EXTRA_TRIALS = "trials"

        private const val CHANNEL_ID = "poc_audio"
        private const val NOTIF_ID = 1
    }

    private var foregroundEntered = false

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onCreate() {
        super.onCreate()
        PocBus.log("Service created")
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        when (intent?.action) {
            ACTION_START -> handleStart()
            ACTION_STOP -> handleStop()
            ACTION_MEASURE -> PocBus.engine?.startLatencyTest(intent?.getIntExtra(EXTRA_TRIALS, 20) ?: 20)
            else -> {
                PocBus.log("Service started without a known action (system restart?) - stopping, not resuming audio")
                stopSelf()
            }
        }
        return START_NOT_STICKY
    }

    private fun handleStart() {
        createChannel()
        try {
            val n = buildNotification("Starting...")
            if (Build.VERSION.SDK_INT >= 30) {
                startForeground(NOTIF_ID, n, ServiceInfo.FOREGROUND_SERVICE_TYPE_MICROPHONE)
            } else {
                startForeground(NOTIF_ID, n)
            }
            foregroundEntered = true
        } catch (e: Exception) {
            PocBus.log("startForeground FAILED: ${e.javaClass.simpleName}: ${e.message}")
            stopSelf()
            return
        }

        val engine = PocBus.engine ?: AudioEngine(applicationContext).also { PocBus.engine = it }
        engine.stateListener = { s, msg ->
            getSystemService(NotificationManager::class.java)
                .notify(NOTIF_ID, buildNotification("$s: $msg"))
        }
        engine.onFatalError = {
            PocBus.log("Fatal audio error - stopping service")
            stopForeground(STOP_FOREGROUND_REMOVE)
            stopSelf()
        }
        engine.start(PocBus.pendingConfig)
    }

    private fun handleStop() {
        PocBus.log("Stop requested -> releasing audio and stopping service")
        PocBus.engine?.stop("Stopped by user")
        if (foregroundEntered) stopForeground(STOP_FOREGROUND_REMOVE)
        stopSelf()
    }

    override fun onTaskRemoved(rootIntent: Intent?) {
        // Swiping the app out of Recents. We deliberately keep running; the test checklist records what the OS does next.
        PocBus.log("onTaskRemoved: app swiped from Recents; service keeps running")
        super.onTaskRemoved(rootIntent)
    }

    override fun onDestroy() {
        PocBus.log("Service destroyed")
        PocBus.engine?.releaseIfArmed()
        PocBus.engine?.stateListener = null   // do not keep a reference to this destroyed service
        PocBus.engine?.onFatalError = null
        super.onDestroy()
    }

    private fun createChannel() {
        val nm = getSystemService(NotificationManager::class.java)
        nm.createNotificationChannel(
            NotificationChannel(CHANNEL_ID, "Audio pipeline", NotificationManager.IMPORTANCE_LOW)
        )
    }

    private fun buildNotification(text: String): Notification {
        val flags = PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
        val open = PendingIntent.getActivity(this, 0, Intent(this, MainActivity::class.java), flags)
        val stop = PendingIntent.getService(
            this, 1, Intent(this, PocService::class.java).setAction(ACTION_STOP), flags
        )
        val stopAction = Notification.Action.Builder(
            Icon.createWithResource(this, android.R.drawable.ic_media_pause), "Stop", stop
        ).build()
        return Notification.Builder(this, CHANNEL_ID)
            .setContentTitle("SmartHear PoC - audio pipeline")
            .setContentText(text)
            .setStyle(Notification.BigTextStyle().bigText(text))
            .setSmallIcon(android.R.drawable.ic_lock_silent_mode_off)
            .setOngoing(true)
            .setContentIntent(open)
            .addAction(stopAction)
            .build()
    }
}
