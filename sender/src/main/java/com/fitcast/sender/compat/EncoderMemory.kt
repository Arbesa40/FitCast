package com.fitcast.sender.compat

import android.content.Context
import android.os.Build

// Remembers the encoder configuration that last worked on this phone
class EncoderMemory(context: Context) {
    private val prefs = context.applicationContext.getSharedPreferences("fitcast_encoder", Context.MODE_PRIVATE)
    private val buildKey = "${Build.FINGERPRINT}"

    data class Remembered(val encoderName: String, val level: QualityLevel, val alignment: Int)

    fun load(): Remembered? {
        if (prefs.getString("build", null) != buildKey) return null
        val name = prefs.getString("encoder", null) ?: return null
        val h = prefs.getInt("height", 0)
        val fps = prefs.getInt("fps", 0)
        if (h <= 0 || fps <= 0) return null
        return Remembered(name, QualityLevel(h, fps), prefs.getInt("align", 8))
    }

    fun save(encoderName: String, level: QualityLevel, alignment: Int) {
        prefs.edit()
            .putString("build", buildKey)
            .putString("encoder", encoderName)
            .putInt("height", level.height)
            .putInt("fps", level.fps)
            .putInt("align", alignment)
            .apply()
    }

    fun clear() = prefs.edit().clear().apply()
}
