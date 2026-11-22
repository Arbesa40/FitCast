package com.fitcast.sender.audio

import android.content.Context
import android.media.AudioManager
import com.fitcast.sender.util.FcLog

// Mutes the phone media volume while casting so sound plays only on the TV
class PhoneAudioMuter(context: Context) {
    private val appContext = context.applicationContext
    private val am = appContext.getSystemService(AudioManager::class.java)

    var isMuted = false
        private set

    fun mute() {
        if (isMuted) return
        try {
            if (am.isStreamMute(AudioManager.STREAM_MUSIC)) return // Already muted by the user so leave it alone
            am.adjustStreamVolume(AudioManager.STREAM_MUSIC, AudioManager.ADJUST_MUTE, 0)
            isMuted = true
            setFlag(appContext, true)
            FcLog.i(TAG, "Phone media sound muted while casting")
        } catch (e: Exception) {
            FcLog.w(TAG, "Could not mute the phone", e)
        }
    }

    fun unmute() {
        if (!isMuted) return
        isMuted = false
        unmuteNow(appContext)
    }

    companion object {
        private const val TAG = "AudioMute"
        private const val PREFS = "fitcast_audio"

        private fun setFlag(context: Context, muted: Boolean) {
            context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit().putBoolean("mutedByFitcast", muted).commit()
        }

        private fun unmuteNow(context: Context) {
            try {
                context.getSystemService(AudioManager::class.java)
                    .adjustStreamVolume(AudioManager.STREAM_MUSIC, AudioManager.ADJUST_UNMUTE, 0)
                FcLog.i(TAG, "Phone media sound restored")
            } catch (e: Exception) {
                FcLog.w(TAG, "Could not unmute the phone", e)
            }
            setFlag(context, false)
        }

        // Restores sound if a previous session was killed while muted
        fun restoreIfNeeded(context: Context) {
            if (context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).getBoolean("mutedByFitcast", false)) {
                unmuteNow(context)
            }
        }
    }
}
