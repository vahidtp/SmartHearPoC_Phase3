package com.designstudio.smarthearpoc

import android.annotation.TargetApi
import android.content.Context
import android.os.PerformanceHintManager

/**
 * Thin wrapper around the Android Dynamic Performance Framework (ADPF) hint session (API 31+).
 * It tells the scheduler that this thread has periodic, deadline-driven work, which can reduce wake-up
 * jitter on some devices. Whether it helps on the HONOR VKP-NX9 is an experiment, not an assumption.
 */
@TargetApi(31)
class HintSession private constructor(private val session: PerformanceHintManager.Session) {

    fun report(workNs: Long) = session.reportActualWorkDuration(if (workNs < 1) 1 else workNs)

    fun close() = session.close()

    companion object {
        /** Returns null if the device does not offer hint sessions. Throws on unexpected platform errors. */
        fun create(ctx: Context, tid: Int, targetNs: Long): HintSession? {
            val mgr = ctx.getSystemService(PerformanceHintManager::class.java) ?: return null
            val s = mgr.createHintSession(intArrayOf(tid), targetNs) ?: return null
            return HintSession(s)
        }
    }
}
