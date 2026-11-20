package com.fitcast.protocol

// Constants shared by the sender (phone) and the receiver (TV)
object Protocol {
    // Wire protocol version
    const val VERSION: Int = 1

    // Size of the fixed packet header in bytes
    const val HEADER_SIZE: Int = 14

    // Largest payload a reader accepts
    const val MAX_PAYLOAD_SIZE: Int = 16 * 1024 * 1024

    // DNS-SD / NsdManager service type advertised by the receiver
    const val NSD_SERVICE_TYPE: String = "_fitcast._tcp"

    // TCP port the receiver listens on by default (used for manual IP entry)
    const val DEFAULT_PORT: Int = 47800

    // Keys used in the NSD TXT record published by the receiver
    object TxtKeys {
        // Protocol version, as a decimal string
        const val VERSION = "v"
        // Human-readable receiver name
        const val NAME = "name"
        // Stable random id of the receiver install, used to recognise trusted receivers
        const val ID = "id"
    }

    // Number of digits in the pairing code shown on the TV
    const val PAIRING_CODE_LENGTH: Int = 4
}
