package com.fitcast.protocol

// Packet types
enum class PacketType(val code: Int) {
    // Capability exchange
    HELLO(0x01),
    // Receiver's verdict on the sender's HELLO (accepted / rejected + reason)
    HELLO_ACK(0x02),

    // Video codec configuration (mime, size, SPS/PPS)
    VIDEO_CONFIG(0x10),
    // One encoded video access unit
    VIDEO_FRAME(0x11),

    // Audio codec configuration (mime, sample rate, channels, CSD-0)
    AUDIO_CONFIG(0x20),
    // One encoded audio access unit (raw AAC, no ADTS header)
    AUDIO_FRAME(0x21),

    // Round-trip-time probe
    PING(0x30),
    PONG(0x31),
    // Receiver asks the sender for an IDR frame (decoder error, frames dropped, just reconfigured)
    REQUEST_KEYFRAME(0x32),
    // Periodic playback statistics from the receiver
    STATS(0x33),
    // Sender → receiver: user-facing notice (black/protected screen, shared app hidden, ...)
    NOTICE(0x34),

    // Orderly disconnect with a reason
    BYE(0x7F);

    companion object {
        private val byCode: Array<PacketType?> = arrayOfNulls<PacketType>(256).also { table ->
            for (t in entries) table[t.code] = t
        }

        // Returns the type for [code], or null if this build does not know it
        fun fromCode(code: Int): PacketType? = if (code in 0..255) byCode[code] else null
    }
}

// Bit flags carried in the packet header's `flags` byte
object PacketFlags {
    // VIDEO_FRAME: this access unit is a sync (IDR) frame; decoding can start here
    const val KEY_FRAME: Int = 0x01

    // The payload contains codec config data in-band (rarely needed; configs normally use *_CONFIG packets)
    const val CODEC_CONFIG: Int = 0x02

    fun has(flags: Int, flag: Int): Boolean = (flags and flag) != 0
}
