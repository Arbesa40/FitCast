package com.fitcast.sender.session

import android.content.Context
import android.os.PowerManager
import com.fitcast.sender.util.FcLog

// Keeps casting going when the phone's screen timeout expires: holds a "screen dim" wake lock while casting
class ScreenKeeper(context: Context) {
    private val pm = context.applicationContext.getSystemService(PowerManager::class.java)
    private var wakeLock: PowerManager.WakeLock? = null

    @Suppress("DEPRECATION") // SCREEN_DIM_WAKE_LOCK is deprecated but still the only way to keep the screen on from a service.
    fun start() {
        if (wakeLock?.isHeld == true) return
        try {
            wakeLock = pm.newWakeLock(PowerManager.SCREEN_DIM_WAKE_LOCK, "FitCast:mirroring").apply {
                setReferenceCounted(false)
                acquire(MAX_HOLD_MS) // safety net: released on stop long before this
            }
        } catch (e: Exception) {
            FcLog.w(TAG, "Could not keep the screen on", e)
        }
    }

    fun stop() {
        try { wakeLock?.takeIf { it.isHeld }?.release() } catch (ignored: Exception) {}
        wakeLock = null
    }

    companion object {
        private const val TAG = "Screen"
        private const val MAX_HOLD_MS = 6 * 60 * 60 * 1000L
    }
}
