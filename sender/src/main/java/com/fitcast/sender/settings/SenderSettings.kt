package com.fitcast.sender.settings

import android.content.Context
import android.content.SharedPreferences
import com.fitcast.sender.video.CropMode
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

data class SenderPrefs(
    val cropMode: CropMode = CropMode.AUTO,
    val maxHeight: Int = 0,
    val maxFps: Int = 0,
    val bitrateMbps: Float = 0f,
    val audioEnabled: Boolean = true,
    val adaptiveBitrate: Boolean = true,
    val verboseLogging: Boolean = false,
)

object SenderSettings {
    private const val FILE = "fitcast_settings"
    private lateinit var prefs: SharedPreferences
    private val state = MutableStateFlow(SenderPrefs())
    val flow: StateFlow<SenderPrefs> = state.asStateFlow()
    val current: SenderPrefs get() = state.value

    fun init(context: Context) {
        if (::prefs.isInitialized) return
        prefs = context.applicationContext.getSharedPreferences(FILE, Context.MODE_PRIVATE)
        state.value = SenderPrefs(
            // Auto became the default so older saved choices reset once
            cropMode = CropMode.fromName(prefs.getString("cropMode2", null)),
            maxHeight = prefs.getInt("maxHeight", 0),
            maxFps = prefs.getInt("maxFps", 0),
            bitrateMbps = prefs.getFloat("bitrateMbps", 0f),
            audioEnabled = prefs.getBoolean("audio", true),
            adaptiveBitrate = prefs.getBoolean("abr", true),
            verboseLogging = prefs.getBoolean("verbose", false),
        )
    }

    fun update(transform: (SenderPrefs) -> SenderPrefs) {
        val next = transform(state.value)
        state.value = next
        prefs.edit()
            .putString("cropMode2", next.cropMode.name)
            .putInt("maxHeight", next.maxHeight)
            .putInt("maxFps", next.maxFps)
            .putFloat("bitrateMbps", next.bitrateMbps)
            .putBoolean("audio", next.audioEnabled)
            .putBoolean("abr", next.adaptiveBitrate)
            .putBoolean("verbose", next.verboseLogging)
            .apply()
    }
}
