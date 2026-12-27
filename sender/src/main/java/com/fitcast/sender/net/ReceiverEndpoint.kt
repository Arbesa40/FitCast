package com.fitcast.sender.net

import com.fitcast.protocol.Protocol

data class ReceiverEndpoint(
    val name: String,
    val host: String,
    val port: Int,
    val id: String = "",
    val protocolVersion: Int = Protocol.VERSION,
) {
    val trustKey: String get() = if (id.isNotEmpty()) "id:$id" else "addr:$host:$port"
}

fun parseManualAddress(text: String): ReceiverEndpoint? {
    val t = text.trim()
    if (t.isEmpty()) return null
    val host: String
    val port: Int
    val colon = t.lastIndexOf(':')
    if (t.startsWith("[")) {
        // IPv6 with a port: [fe80::1]:47800
        val close = t.indexOf(']')
        if (close < 2) return null
        host = t.substring(1, close)
        val rest = t.substring(close + 1)
        port = when {
            rest.isEmpty() -> Protocol.DEFAULT_PORT
            rest.startsWith(":") -> rest.substring(1).toIntOrNull() ?: return null
            else -> return null
        }
    } else if (colon > 0 && t.count { it == ':' } == 1) {
        host = t.substring(0, colon)
        port = t.substring(colon + 1).toIntOrNull() ?: return null
    } else {
        host = t
        port = Protocol.DEFAULT_PORT
    }
    if (port !in 1..65535 || host.isBlank() || host.any { it.isWhitespace() }) return null
    return ReceiverEndpoint(name = host, host = host, port = port)
}
