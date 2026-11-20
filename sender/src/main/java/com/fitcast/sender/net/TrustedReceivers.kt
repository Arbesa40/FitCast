package com.fitcast.sender.net

import android.content.Context

// Pairing tokens issued by receivers after a correct 4-digit code, so later connections to the same TV don't ask for the code again
class TrustedReceivers(context: Context) {
    private val prefs = context.applicationContext.getSharedPreferences("fitcast_trusted", Context.MODE_PRIVATE)

    fun tokenFor(endpoint: ReceiverEndpoint): String = prefs.getString(endpoint.trustKey, null) ?: ""

    fun save(endpoint: ReceiverEndpoint, token: String) {
        if (token.isNotEmpty()) prefs.edit().putString(endpoint.trustKey, token).apply()
    }

    fun forget(endpoint: ReceiverEndpoint) = prefs.edit().remove(endpoint.trustKey).apply()

    // Forgets every TV's pairing token (the manual address is kept)
    fun forgetAll() {
        val last = lastManualAddress
        prefs.edit().clear().putString("lastManual", last).apply()
    }

    fun isTrusted(endpoint: ReceiverEndpoint): Boolean = tokenFor(endpoint).isNotEmpty()

    var lastManualAddress: String
        get() = prefs.getString("lastManual", "") ?: ""
        set(value) = prefs.edit().putString("lastManual", value).apply()
}
