package com.fitcast.sender.net

import com.fitcast.protocol.Protocol

// A receiver found on the network (or typed in manually)
data class ReceiverEndpoint(
    val name: String,
    val host: String,
    val port: Int,
    // Stable receiver id from the NSD TXT record ("" for manual entries)
    val id: String = "",
    val protocolVersion: Int = Protocol.VERSION,
) {
    // Key used to remember the pairing token for this receiver
    val trustKey: String get() = if (id.isNotEmpty()) "id:$id" else "addr:$host:$port"
}

// "192.168.1.20" or "192.168.1.20:47800" → endpoint, or null if it doesn't parse
fun parseManualAddress(text: String): ReceiverEndpoint? {
    val t = text.trim()
    if (t.isEmpty()) return null
    val host: String
    val port: Int
    val colon = t.lastIndexOf(':')
    if (colon > 0 && t.count { it == ':' } == 1) {
        host = t.substring(0, colon)
        port = t.substring(colon + 1).toIntOrNull() ?: return null
    } else {
        host = t
        port = Protocol.DEFAULT_PORT
    }
    if (port !in 1..65535 || host.isBlank() || host.any { it.isWhitespace() }) return null
    return ReceiverEndpoint(name = host, host = host, port = port)
}
