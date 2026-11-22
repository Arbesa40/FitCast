package com.fitcast.protocol

enum class PacketType(val code: Int) {
    HELLO(0x01),
    HELLO_ACK(0x02),

    VIDEO_CONFIG(0x10),
    VIDEO_FRAME(0x11),

    AUDIO_CONFIG(0x20),
    AUDIO_FRAME(0x21),

    PING(0x30),
    PONG(0x31),
    REQUEST_KEYFRAME(0x32),
    STATS(0x33),
    NOTICE(0x34),

    BYE(0x7F);

    companion object {
        private val byCode: Array<PacketType?> = arrayOfNulls<PacketType>(256).also { table ->
            for (t in entries) table[t.code] = t
        }

        fun fromCode(code: Int): PacketType? = if (code in 0..255) byCode[code] else null
    }
}

object PacketFlags {
    const val KEY_FRAME: Int = 0x01

    fun has(flags: Int, flag: Int): Boolean = (flags and flag) != 0
}
