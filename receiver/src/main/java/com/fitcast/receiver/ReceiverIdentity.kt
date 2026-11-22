package com.fitcast.receiver

import android.content.Context
import android.os.Build
import android.provider.Settings
import com.fitcast.protocol.Pairing
import java.util.UUID

class ReceiverIdentity(context: Context) {
    private val appContext = context.applicationContext
    private val prefs = appContext.getSharedPreferences("fitcast_receiver", Context.MODE_PRIVATE)

    val id: String = prefs.getString("id", null) ?: UUID.randomUUID().toString().replace("-", "").take(16).also {
        prefs.edit().putString("id", it).apply()
    }

    val name: String
        get() {
            val deviceName = if (Build.VERSION.SDK_INT >= 25) {
                Settings.Global.getString(appContext.contentResolver, Settings.Global.DEVICE_NAME)
            } else null
            return deviceName?.takeIf { it.isNotBlank() }
                ?: "${Build.MANUFACTURER.replaceFirstChar { it.uppercase() }} ${Build.MODEL}"
        }

    var pairingCode: String = Pairing.newCode()
        private set

    fun newPairingCode() {
        pairingCode = Pairing.newCode()
    }

    fun isTrustedToken(token: String): Boolean {
        if (token.isEmpty()) return false
        val tokens = prefs.getStringSet("tokens", emptySet()) ?: emptySet()
        return tokens.any { Pairing.secretsMatch(it, token) }
    }

    fun issueToken(): String {
        val token = Pairing.newToken()
        val tokens = (prefs.getStringSet("tokens", emptySet()) ?: emptySet()).toMutableSet()
        tokens += token
        // Keep the token list bounded
        while (tokens.size > 50) tokens.remove(tokens.first())
        prefs.edit().putStringSet("tokens", tokens).apply()
        return token
    }

    fun forgetAllPhones() {
        prefs.edit().remove("tokens").apply()
    }
}
