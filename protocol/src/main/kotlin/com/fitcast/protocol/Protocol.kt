package com.fitcast.protocol

object Protocol {
    const val VERSION: Int = 1

    const val HEADER_SIZE: Int = 14

    const val MAX_PAYLOAD_SIZE: Int = 16 * 1024 * 1024

    const val NSD_SERVICE_TYPE: String = "_fitcast._tcp"

    const val DEFAULT_PORT: Int = 47800

    object TxtKeys {
        const val VERSION = "v"
        const val NAME = "name"
        const val ID = "id"
    }

    const val PAIRING_CODE_LENGTH: Int = 4
}
