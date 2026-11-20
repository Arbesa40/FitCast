package com.fitcast.sender.compat

import android.content.Context
import android.os.Build
import android.os.PowerManager
import com.fitcast.protocol.Protocol
import com.fitcast.sender.BuildConfig
import com.fitcast.sender.session.SessionRepository
import com.fitcast.sender.settings.SenderSettings
import com.fitcast.sender.util.FcLog

// Builds the text behind the "Copy diagnostics" button
object Diagnostics {
    fun build(context: Context): String = buildString {
        appendLine("FitCast diagnostics")
        appendLine("App ${BuildConfig.VERSION_NAME} (${BuildConfig.VERSION_CODE}), protocol v${Protocol.VERSION}")
        appendLine("Device: ${Build.MANUFACTURER} ${Build.MODEL} (${Build.DEVICE}), board ${Build.BOARD}, hardware ${Build.HARDWARE}")
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) appendLine("SoC: ${Build.SOC_MANUFACTURER} ${Build.SOC_MODEL}")
        appendLine("Android ${Build.VERSION.RELEASE} (API ${Build.VERSION.SDK_INT}), security patch ${Build.VERSION.SECURITY_PATCH}")
        val pm = context.getSystemService(PowerManager::class.java)
        appendLine("Ignoring battery optimizations: ${pm.isIgnoringBatteryOptimizations(context.packageName)}")
        appendLine()
        appendLine("Display: ${DisplayMetricsReader(context).read().describe()}")
        appendLine()
        appendLine("H.264 encoders (best first):")
        val encoders = EncoderProbe.encoders()
        if (encoders.isEmpty()) appendLine("  none found!")
        encoders.forEach { appendLine("  ${it.describe()}") }
        appendLine("Encodable video types: ${EncoderProbe.encodableVideoMimes()}")
        appendLine("Remembered working config: ${EncoderMemory(context).load() ?: "none yet"}")
        appendLine()
        appendLine("Settings: ${SenderSettings.current}")
        val st = SessionRepository.state.value
        appendLine("Session: ${st.phase} ${st.targetName} ${st.message ?: ""}")
        appendLine("Stats: ${st.stats}")
        appendLine()
        appendLine("Recent log:")
        FcLog.recentLines().takeLast(150).forEach { appendLine(it) }
    }
}
