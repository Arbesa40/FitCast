package com.fitcast.protocol

import java.nio.charset.StandardCharsets

// UDP-broadcast discovery, used alongside NSD/mDNS because many routers and phones drop the multicast packets mDNS relies on
object Discovery {
    // UDP port receivers listen on for discovery requests
    const val PORT = 47801

    private const val REQUEST_PREFIX = "FITCAST-DISCOVER"
    private const val RESPONSE_PREFIX = "FITCAST-HERE"
    private const val MAX_NAME_BYTES = 200

    data class Response(val name: String, val port: Int, val id: String, val version: Int)

    fun encodeRequest(): ByteArray = "$REQUEST_PREFIX ${Protocol.VERSION}".toByteArray(StandardCharsets.UTF_8)

    fun isRequest(data: ByteArray, length: Int): Boolean {
        if (length < REQUEST_PREFIX.length || length > 64) return false
        return String(data, 0, length, StandardCharsets.UTF_8).startsWith(REQUEST_PREFIX)
    }

    fun encodeResponse(name: String, port: Int, id: String, version: Int = Protocol.VERSION): ByteArray {
        val safeName = name.replace('\n', ' ').replace('\r', ' ').let { n ->
            // Keep the datagram small even for very long device names.
            var s = n
            while (s.toByteArray(StandardCharsets.UTF_8).size > MAX_NAME_BYTES) s = s.dropLast(1)
            s
        }
        val safeId = id.filter { it.isLetterOrDigit() }
        return "$RESPONSE_PREFIX\nv=$version\nport=$port\nid=$safeId\nname=$safeName".toByteArray(StandardCharsets.UTF_8)
    }

    // Parses a receiver's answer; returns null for anything that isn't a valid FitCast response
    fun decodeResponse(data: ByteArray, length: Int): Response? {
        if (length <= 0 || length > 1024) return null
        val text = String(data, 0, length, StandardCharsets.UTF_8)
        val lines = text.split('\n')
        if (lines.firstOrNull() != RESPONSE_PREFIX) return null
        val fields = lines.drop(1).mapNotNull { line ->
            val eq = line.indexOf('=')
            if (eq <= 0) null else line.substring(0, eq) to line.substring(eq + 1)
        }.toMap()
        val port = fields["port"]?.toIntOrNull()?.takeIf { it in 1..65535 } ?: return null
        val version = fields["v"]?.toIntOrNull() ?: return null
        val name = fields["name"]?.takeIf { it.isNotBlank() } ?: return null
        return Response(name = name, port = port, id = fields["id"] ?: "", version = version)
    }
}
