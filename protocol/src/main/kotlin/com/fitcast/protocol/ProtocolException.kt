package com.fitcast.protocol

import java.io.IOException

open class ProtocolException(message: String, cause: Throwable? = null) : IOException(message, cause)

class ProtocolVersionMismatchException(val remoteVersion: Int) : ProtocolException(
    "Protocol version mismatch: this app speaks v${Protocol.VERSION}, the other device speaks v$remoteVersion. " +
        "Update FitCast on both devices to the same version."
)
