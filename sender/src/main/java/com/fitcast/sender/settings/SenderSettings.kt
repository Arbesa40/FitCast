package com.fitcast.sender.settings

import android.content.Context
import android.content.SharedPreferences
import com.fitcast.sender.video.CropMode
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

// User settings
data class SenderPrefs(
    // Crop mode used while the phone is landscape (portrait uses NONE unless AUTO)
    val cropMode: CropMode = CropMode.AUTO,
    // Max encode height: 0 = auto (capability probe), else 1080 / 720 / 540
    val maxHeight: Int = 0,
    // Max frame rate: 0 = auto, else 60 / 30
    val maxFps: Int = 0,
    // Bitrate in Mbps: 0 = auto (scaled from 8 Mbps at 1080p60)
    val bitrateMbps: Float = 0f,
    val audioEnabled: Boolean = true,
    val adaptiveBitrate: Boolean = true,
    val verboseLogging: Boolean = false,
)

// SharedPreferences-backed settings exposed as a StateFlow so the UI and the service stay in sync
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
            // "cropMode2": Auto became the default in v0.7; earlier saved choices start from Auto once.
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
