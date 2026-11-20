package com.fitcast.protocol

// Typed control messages
sealed interface Message {
    val type: PacketType
    fun encode(): ByteArray

    companion object {
        // Decodes a control packet into its message
        fun decode(packet: Packet): Message? {
            val r = PayloadReader(packet.payload, 0, packet.length)
            return when (packet.type) {
                PacketType.HELLO -> Hello.decode(r)
                PacketType.HELLO_ACK -> HelloAck.decode(r)
                PacketType.VIDEO_CONFIG -> VideoConfig.decode(r)
                PacketType.AUDIO_CONFIG -> AudioConfig.decode(r)
                PacketType.PING -> Ping.decode(r)
                PacketType.PONG -> Pong.decode(r)
                PacketType.REQUEST_KEYFRAME -> RequestKeyframe
                PacketType.STATS -> Stats.decode(r)
                PacketType.NOTICE -> Notice.decode(r)
                PacketType.BYE -> Bye.decode(r)
                PacketType.VIDEO_FRAME, PacketType.AUDIO_FRAME, null -> null
            }
        }
    }
}

// Physical display of a device, as measured at runtime (never hard-coded)
data class DisplayInfo(
    val widthPx: Int,
    val heightPx: Int,
    val densityDpi: Int,
    val refreshRateHz: Float,
) {
    // width / height, e.g
    val aspectRatio: Float get() = if (heightPx == 0) 0f else widthPx.toFloat() / heightPx

    internal fun write(w: PayloadWriter) {
        w.i32(widthPx).i32(heightPx).i32(densityDpi).f32(refreshRateHz)
    }

    internal companion object {
        fun read(r: PayloadReader) = DisplayInfo(r.i32(), r.i32(), r.i32(), r.f32())
    }
}

// Largest video the device can encode (sender) or decode (receiver)
data class VideoLimits(
    val maxWidth: Int,
    val maxHeight: Int,
    val maxFps: Int,
) {
    internal fun write(w: PayloadWriter) {
        w.i32(maxWidth).i32(maxHeight).i32(maxFps)
    }

    internal companion object {
        fun read(r: PayloadReader) = VideoLimits(r.i32(), r.i32(), r.i32())
    }
}

// Capability exchange, sent by both sides (see the handshake diagram on [Message])
data class Hello(
    val protocolVersion: Int = Protocol.VERSION,
    val role: Role,
    // User-visible device name ("Edwin's Pixel", "Living room TV")
    val deviceName: String,
    // Manufacturer + model, for diagnostics ("samsung SM-A546E")
    val deviceModel: String,
    // Sender: the 4-digit code typed by the user, or "" when presenting [pairingToken]
    val pairingCode: String = "",
    // Sender: token from an earlier successful pairing with this receiver, or ""
    val pairingToken: String = "",
    val display: DisplayInfo,
    // Sender: max encode size
    val videoLimits: VideoLimits,
    // MIME types, e.g
    val videoCodecs: List<String>,
    // MIME types, e.g
    val audioCodecs: List<String>,
) : Message {
    enum class Role(val code: Int) {
        SENDER(1), RECEIVER(2);

        companion object {
            fun fromCode(code: Int): Role =
                entries.firstOrNull { it.code == code } ?: throw ProtocolException("Unknown HELLO role $code")
        }
    }

    override val type get() = PacketType.HELLO

    override fun encode(): ByteArray = PayloadWriter(128)
        .u16(protocolVersion)
        .u8(role.code)
        .string(deviceName)
        .string(deviceModel)
        .string(pairingCode)
        .string(pairingToken)
        .also { display.write(it) }
        .also { videoLimits.write(it) }
        .stringList(videoCodecs)
        .stringList(audioCodecs)
        .toByteArray()

    companion object {
        // Reads only the protocol version from a HELLO payload
        fun peekVersion(packet: Packet): Int = PayloadReader(packet.payload, 0, packet.length).u16()

        internal fun decode(r: PayloadReader): Hello {
            val version = r.u16()
            if (version != Protocol.VERSION) throw ProtocolVersionMismatchException(version)
            return Hello(
                protocolVersion = version,
                role = Role.fromCode(r.u8()),
                deviceName = r.string(),
                deviceModel = r.string(),
                pairingCode = r.string(),
                pairingToken = r.string(),
                display = DisplayInfo.read(r),
                videoLimits = VideoLimits.read(r),
                videoCodecs = r.stringList(),
                audioCodecs = r.stringList(),
            )
        }
    }
}

// Receiver's answer to the sender's HELLO
data class HelloAck(
    val status: Status,
    val protocolVersion: Int = Protocol.VERSION,
    // Human-readable explanation, shown to the user on rejection
    val message: String = "",
    // On OK: token the sender stores to reconnect later without a code
    val pairingToken: String = "",
) : Message {
    enum class Status(val code: Int) {
        OK(0),
        VERSION_MISMATCH(1),
        // Unknown sender and no code given: ask the user for the code shown on the TV
        PAIRING_REQUIRED(2),
        BAD_PAIRING_CODE(3),
        // Another phone is already streaming to this receiver
        BUSY(4),
        ERROR(5);

        companion object {
            fun fromCode(code: Int): Status = entries.firstOrNull { it.code == code } ?: ERROR
        }
    }

    override val type get() = PacketType.HELLO_ACK

    override fun encode(): ByteArray = PayloadWriter()
        .u8(status.code).u16(protocolVersion).string(message).string(pairingToken)
        .toByteArray()

    companion object {
        internal fun decode(r: PayloadReader) =
            HelloAck(Status.fromCode(r.u8()), r.u16(), r.string(), r.string())
    }
}

// Video stream configuration
class VideoConfig(
    // MediaFormat MIME type, e.g
    val mime: String,
    val width: Int,
    val height: Int,
    val fps: Int,
    val bitrate: Int,
    // Codec-specific data
    val csd0: ByteArray,
    val csd1: ByteArray = Packet.EMPTY,
) : Message {
    override val type get() = PacketType.VIDEO_CONFIG

    override fun encode(): ByteArray = PayloadWriter(64 + csd0.size + csd1.size)
        .string(mime).i32(width).i32(height).i32(fps).i32(bitrate).bytes(csd0).bytes(csd1)
        .toByteArray()

    override fun equals(other: Any?) = other is VideoConfig && mime == other.mime &&
        width == other.width && height == other.height && fps == other.fps && bitrate == other.bitrate &&
        csd0.contentEquals(other.csd0) && csd1.contentEquals(other.csd1)

    override fun hashCode() = listOf(mime, width, height, fps, bitrate, csd0.contentHashCode(), csd1.contentHashCode()).hashCode()

    override fun toString() =
        "VideoConfig($mime ${width}x$height@$fps bitrate=$bitrate csd0=${csd0.size}B csd1=${csd1.size}B)"

    companion object {
        internal fun decode(r: PayloadReader) =
            VideoConfig(r.string(), r.i32(), r.i32(), r.i32(), r.i32(), r.bytes(), r.bytes())
    }
}

// Audio stream configuration
class AudioConfig(
    // e.g
    val mime: String,
    val sampleRate: Int,
    val channelCount: Int,
    val bitrate: Int,
    // For AAC: the 2-byte AudioSpecificConfig
    val csd0: ByteArray,
) : Message {
    override val type get() = PacketType.AUDIO_CONFIG

    override fun encode(): ByteArray = PayloadWriter(32 + csd0.size)
        .string(mime).i32(sampleRate).i32(channelCount).i32(bitrate).bytes(csd0)
        .toByteArray()

    override fun equals(other: Any?) = other is AudioConfig && mime == other.mime &&
        sampleRate == other.sampleRate && channelCount == other.channelCount &&
        bitrate == other.bitrate && csd0.contentEquals(other.csd0)

    override fun hashCode() = listOf(mime, sampleRate, channelCount, bitrate, csd0.contentHashCode()).hashCode()

    override fun toString() = "AudioConfig($mime ${sampleRate}Hz ch=$channelCount bitrate=$bitrate csd0=${csd0.size}B)"

    companion object {
        internal fun decode(r: PayloadReader) =
            AudioConfig(r.string(), r.i32(), r.i32(), r.i32(), r.bytes())
    }
}

// RTT probe
data class Ping(val id: Int, val sentAtUs: Long) : Message {
    override val type get() = PacketType.PING
    override fun encode(): ByteArray = PayloadWriter(12).i32(id).i64(sentAtUs).toByteArray()

    companion object {
        internal fun decode(r: PayloadReader) = Ping(r.i32(), r.i64())
    }
}

// Answer to [Ping]
data class Pong(val id: Int, val pingSentAtUs: Long, val repliedAtUs: Long) : Message {
    override val type get() = PacketType.PONG
    override fun encode(): ByteArray = PayloadWriter(20).i32(id).i64(pingSentAtUs).i64(repliedAtUs).toByteArray()

    companion object {
        internal fun decode(r: PayloadReader) = Pong(r.i32(), r.i64(), r.i64())
    }
}

// Receiver → sender: please send an IDR frame as soon as possible
data object RequestKeyframe : Message {
    override val type get() = PacketType.REQUEST_KEYFRAME
    override fun encode(): ByteArray = Packet.EMPTY
}

// Periodic playback statistics from receiver to sender (for the sender's stats UI and adaptive bitrate)
data class Stats(
    val framesReceived: Long,
    val framesRendered: Long,
    val framesDropped: Long,
    // How much decoded-but-not-yet-shown video is buffered, in ms
    val bufferedMs: Int,
    val avgDecodeMs: Float,
    val renderFps: Float,
) : Message {
    override val type get() = PacketType.STATS

    override fun encode(): ByteArray = PayloadWriter(40)
        .i64(framesReceived).i64(framesRendered).i64(framesDropped)
        .i32(bufferedMs).f32(avgDecodeMs).f32(renderFps)
        .toByteArray()

    companion object {
        internal fun decode(r: PayloadReader) = Stats(r.i64(), r.i64(), r.i64(), r.i32(), r.f32(), r.f32())
    }
}

// Sender → receiver: something the TV viewer should know about
data class Notice(val kind: Kind, val message: String = "") : Message {
    enum class Kind(val code: Int) {
        CLEAR(0),
        // Captured frames are completely black, usually a protected (FLAG_SECURE / DRM) app
        BLACK_SCREEN(1),
        // Android 14+ single-app sharing: the shared app is not visible on the phone right now
        CONTENT_HIDDEN(2),
        INFO(3);

        companion object {
            fun fromCode(code: Int): Kind = entries.firstOrNull { it.code == code } ?: INFO
        }
    }

    override val type get() = PacketType.NOTICE
    override fun encode(): ByteArray = PayloadWriter().u8(kind.code).string(message).toByteArray()

    companion object {
        internal fun decode(r: PayloadReader) = Notice(Kind.fromCode(r.u8()), r.string())
    }
}

// Orderly disconnect
data class Bye(val reason: Reason, val message: String = "") : Message {
    enum class Reason(val code: Int) {
        USER_STOPPED(0),
        // Capture ended by the system (e.g. user revoked screen sharing, Android 14 single-app share closed)
        CAPTURE_ENDED(1),
        ERROR(2),
        PROTOCOL_ERROR(3),
        // Receiver app closing or TV going to sleep
        SHUTDOWN(4),
        UNKNOWN(255);

        companion object {
            fun fromCode(code: Int): Reason = entries.firstOrNull { it.code == code } ?: UNKNOWN
        }
    }

    override val type get() = PacketType.BYE
    override fun encode(): ByteArray = PayloadWriter().u8(reason.code).string(message).toByteArray()

    companion object {
        internal fun decode(r: PayloadReader) = Bye(Reason.fromCode(r.u8()), r.string())
    }
}
