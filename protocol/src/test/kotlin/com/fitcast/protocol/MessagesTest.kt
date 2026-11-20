package com.fitcast.protocol

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream

class MessagesTest {

    // Sends [message] through a real PacketWriter → PacketReader → Message.decode pipeline
    private fun roundTrip(message: Message): Message {
        val out = ByteArrayOutputStream()
        PacketWriter(out).write(message)
        val packet = PacketReader(TrickleInputStream(out.toByteArray(), 5)).read()!!
        assertEquals(message.type, packet.type)
        return Message.decode(packet)!!
    }

    private val senderHello = Hello(
        role = Hello.Role.SENDER,
        deviceName = "Edwin's Phone 📱",
        deviceModel = "samsung SM-A546E",
        pairingCode = "0427",
        display = DisplayInfo(1080, 2340, 450, 120f),
        videoLimits = VideoLimits(1920, 1088, 60),
        videoCodecs = listOf("video/avc", "video/hevc"),
        audioCodecs = listOf("audio/mp4a-latm"),
    )

    @Test
    fun helloRoundTrip() {
        assertEquals(senderHello, roundTrip(senderHello))

        val receiverHello = Hello(
            role = Hello.Role.RECEIVER,
            deviceName = "Living room TV",
            deviceModel = "Xiaomi MiTV-AFKR0",
            display = DisplayInfo(3840, 2160, 320, 59.94f),
            videoLimits = VideoLimits(3840, 2160, 60),
            videoCodecs = listOf("video/avc"),
            audioCodecs = emptyList(),
        )
        assertEquals(receiverHello, roundTrip(receiverHello))
    }

    @Test
    fun displayAspectRatio() {
        assertEquals(16f / 9f, DisplayInfo(1920, 1080, 320, 60f).aspectRatio, 1e-4f)
        assertEquals(0f, DisplayInfo(0, 0, 0, 0f).aspectRatio, 0f)
    }

    @Test
    fun helloFromOtherVersionIsReportedNotMisparsed() {
        val future = senderHello.copy(protocolVersion = Protocol.VERSION + 1)
        val packet = Packet(PacketType.HELLO.code, payload = future.encode()).also { it.length = it.payload.size }

        assertEquals(Protocol.VERSION + 1, Hello.peekVersion(packet))
        try {
            Message.decode(packet)
            fail("expected ProtocolVersionMismatchException")
        } catch (e: ProtocolVersionMismatchException) {
            assertEquals(Protocol.VERSION + 1, e.remoteVersion)
            assertTrue(e.message!!.contains("v${Protocol.VERSION}"))
        }
    }

    @Test
    fun peekVersionWorksOnPayloadThatIsOnlyTheVersion() {
        // A hypothetical future HELLO we can't parse beyond the first field.
        val payload = PayloadWriter().u16(99).toByteArray()
        val packet = Packet(PacketType.HELLO.code, payload = payload, length = payload.size)
        assertEquals(99, Hello.peekVersion(packet))
    }

    @Test
    fun helloAckRoundTripAllStatuses() {
        for (status in HelloAck.Status.entries) {
            val ack = HelloAck(status, message = "because $status", pairingToken = Pairing.newToken())
            assertEquals(ack, roundTrip(ack))
        }
    }

    @Test
    fun unknownAckStatusMapsToError() {
        val payload = PayloadWriter().u8(200).u16(1).string("").string("").toByteArray()
        val packet = Packet(PacketType.HELLO_ACK.code, payload = payload, length = payload.size)
        assertEquals(HelloAck.Status.ERROR, (Message.decode(packet) as HelloAck).status)
    }

    @Test
    fun videoConfigRoundTrip() {
        val sps = byteArrayOf(0, 0, 0, 1, 0x67, 0x42, 0x00, 0x1F, 0x11)
        val pps = byteArrayOf(0, 0, 0, 1, 0x68, 0xCE.toByte(), 0x3C, 0x80.toByte())
        val config = VideoConfig("video/avc", 1920, 1080, 60, 8_000_000, sps, pps)
        val decoded = roundTrip(config)
        assertEquals(config, decoded)
        assertEquals(config.hashCode(), decoded.hashCode())
        assertNotEquals(config, VideoConfig("video/avc", 1920, 1080, 60, 8_000_000, sps, byteArrayOf()))
    }

    @Test
    fun videoConfigWithoutCsd1() {
        val config = VideoConfig("video/hevc", 1280, 720, 30, 4_000_000, byteArrayOf(1, 2, 3))
        assertEquals(config, roundTrip(config))
    }

    @Test
    fun audioConfigRoundTrip() {
        val config = AudioConfig("audio/mp4a-latm", 48_000, 2, 128_000, byteArrayOf(0x11, 0x90.toByte()))
        assertEquals(config, roundTrip(config))
    }

    @Test
    fun pingPongRoundTrip() {
        val ping = Ping(7, MonotonicClock.nowUs())
        assertEquals(ping, roundTrip(ping))
        val pong = Pong(7, ping.sentAtUs, ping.sentAtUs + 12_345)
        assertEquals(pong, roundTrip(pong))
    }

    @Test
    fun requestKeyframeRoundTrip() {
        assertSame(RequestKeyframe, roundTrip(RequestKeyframe))
    }

    @Test
    fun statsRoundTrip() {
        val stats = Stats(10_000, 9_950, 50, 42, 3.5f, 59.94f)
        assertEquals(stats, roundTrip(stats))
    }

    @Test
    fun byeRoundTrip() {
        for (reason in Bye.Reason.entries) {
            val bye = Bye(reason, "bye: $reason")
            assertEquals(bye, roundTrip(bye))
        }
    }

    @Test
    fun noticeRoundTrip() {
        for (kind in Notice.Kind.entries) {
            val notice = Notice(kind, "notice $kind")
            assertEquals(notice, roundTrip(notice))
        }
    }

    @Test
    fun mediaPacketsAreNotDecodedAsMessages() {
        assertNull(Message.decode(Packet(PacketType.VIDEO_FRAME.code)))
        assertNull(Message.decode(Packet(PacketType.AUDIO_FRAME.code)))
    }

    @Test
    fun truncatedMessagesThrowProtocolExceptionNotIndexErrors() {
        val messages = listOf(
            senderHello,
            HelloAck(HelloAck.Status.OK, message = "hi", pairingToken = "abc"),
            VideoConfig("video/avc", 1, 2, 3, 4, byteArrayOf(1, 2, 3), byteArrayOf(4, 5)),
            AudioConfig("audio/mp4a-latm", 48_000, 2, 128_000, byteArrayOf(1, 2)),
            Ping(1, 2), Pong(1, 2, 3), Stats(1, 2, 3, 4, 5f, 6f), Bye(Bye.Reason.ERROR, "x"),
            Notice(Notice.Kind.BLACK_SCREEN, "y"),
        )
        for (m in messages) {
            val full = m.encode()
            for (cut in 0 until full.size) {
                val packet = Packet(m.type.code, payload = full.copyOf(cut), length = cut)
                try {
                    Message.decode(packet)
                    fail("expected ProtocolException for ${m.type} cut at $cut/${full.size}")
                } catch (expected: ProtocolException) {
                }
            }
        }
    }

    @Test
    fun trailingBytesFromNewerPeerAreIgnored() {
        val payload = PayloadWriter().i32(5).i64(77).string("future field").toByteArray()
        val packet = Packet(PacketType.PING.code, payload = payload, length = payload.size)
        assertEquals(Ping(5, 77), Message.decode(packet))
    }

    @Test
    fun hugeByteArrayLengthIsRejected() {
        val payload = PayloadWriter().string("video/avc").i32(1).i32(1).i32(1).i32(1).i32(Int.MAX_VALUE).toByteArray()
        val packet = Packet(PacketType.VIDEO_CONFIG.code, payload = payload, length = payload.size)
        try {
            Message.decode(packet)
            fail("expected ProtocolException")
        } catch (expected: ProtocolException) {
        }
    }

    @Test
    fun negativeByteArrayLengthIsRejected() {
        val payload = PayloadWriter().string("audio/x").i32(1).i32(1).i32(1).i32(-5).toByteArray()
        val packet = Packet(PacketType.AUDIO_CONFIG.code, payload = payload, length = payload.size)
        try {
            Message.decode(packet)
            fail("expected ProtocolException")
        } catch (expected: ProtocolException) {
        }
    }

    @Test
    fun pairingCodes() {
        repeat(500) {
            val code = Pairing.newCode()
            assertTrue("bad code $code", Pairing.isWellFormedCode(code))
        }
        assertFalse(Pairing.isWellFormedCode("123"))
        assertFalse(Pairing.isWellFormedCode("12a4"))
        assertFalse(Pairing.isWellFormedCode("١٢٣٤")) // non-ASCII digits are rejected
        assertTrue(Pairing.secretsMatch("0427", "0427"))
        assertFalse(Pairing.secretsMatch("0427", "0428"))
        assertFalse(Pairing.secretsMatch("", ""))
        assertEquals(32, Pairing.newToken().length)
        assertNotEquals(Pairing.newToken(), Pairing.newToken())
    }

    @Test
    fun packetTypeCodesAreUniqueAndStable() {
        assertEquals(PacketType.entries.size, PacketType.entries.map { it.code }.toSet().size)
        for (t in PacketType.entries) assertSame(t, PacketType.fromCode(t.code))
        assertNull(PacketType.fromCode(-1))
        assertNull(PacketType.fromCode(256))
        // Wire codes must never change; this guards against accidental renumbering.
        assertEquals(0x01, PacketType.HELLO.code)
        assertEquals(0x11, PacketType.VIDEO_FRAME.code)
        assertEquals(0x21, PacketType.AUDIO_FRAME.code)
        assertEquals(0x7F, PacketType.BYE.code)
    }
}
