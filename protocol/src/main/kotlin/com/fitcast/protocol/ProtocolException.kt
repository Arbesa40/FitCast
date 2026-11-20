package com.fitcast.protocol

import java.io.IOException

// The peer sent bytes that do not form a valid FitCast packet or message
open class ProtocolException(message: String, cause: Throwable? = null) : IOException(message, cause)

// The peer speaks a different protocol version
class ProtocolVersionMismatchException(val remoteVersion: Int) : ProtocolException(
    "Protocol version mismatch: this app speaks v${Protocol.VERSION}, the other device speaks v$remoteVersion. " +
        "Update FitCast on both devices to the same version."
)
