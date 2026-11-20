package com.fitcast.protocol

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.EOFException
import java.nio.ByteBuffer
import java.util.Random

class FramingTest {

    private fun randomBytes(size: Int, seed: Long = 42L) = ByteArray(size).also { Random(seed).nextBytes(it) }

    private fun encode(block: (PacketWriter) -> Unit): ByteArray {
        val out = ByteArrayOutputStream()
        block(PacketWriter(out))
        return out.toByteArray()
    }

    @Test
    fun headerLayoutIsBigEndianAndFourteenBytes() {
        val bytes = encode {
            it.write(PacketType.VIDEO_FRAME, byteArrayOf(9, 8, 7), flags = PacketFlags.KEY_FRAME, ptsUs = 0x0102030405060708L)
        }
        val expected = byteArrayOf(
            0x11, // type VIDEO_FRAME
            0x01, // flags KEY_FRAME
            1, 2, 3, 4, 5, 6, 7, 8, // ptsUs
            0, 0, 0, 3, // length
            9, 8, 7, // payload
        )
        assertArrayEquals(expected, bytes)
        assertEquals(Protocol.HEADER_SIZE + 3, bytes.size)
    }

    @Test
    fun roundTripSinglePacket() {
        val payload = randomBytes(1234)
        val bytes = encode { it.write(PacketType.AUDIO_FRAME, payload, ptsUs = 987_654_321L) }

        val p = PacketReader(ByteArrayInputStream(bytes)).read()!!
        assertEquals(PacketType.AUDIO_FRAME, p.type)
        assertEquals(0, p.flags)
        assertEquals(987_654_321L, p.ptsUs)
        assertArrayEquals(payload, p.payloadCopy())
    }

    @Test
    fun negativeAndExtremeTimestampsSurvive() {
        for (pts in longArrayOf(0L, -1L, Long.MIN_VALUE, Long.MAX_VALUE, 1L shl 40)) {
            val bytes = encode { it.write(PacketType.VIDEO_FRAME, ptsUs = pts) }
            assertEquals(pts, PacketReader(ByteArrayInputStream(bytes)).read()!!.ptsUs)
        }
    }

    @Test
    fun emptyPayload() {
        val bytes = encode { it.write(PacketType.REQUEST_KEYFRAME) }
        assertEquals(Protocol.HEADER_SIZE, bytes.size)
        val p = PacketReader(ByteArrayInputStream(bytes)).read()!!
        assertEquals(PacketType.REQUEST_KEYFRAME, p.type)
        assertEquals(0, p.length)
    }

    @Test
    fun payloadSubRange() {
        val src = byteArrayOf(0, 1, 2, 3, 4, 5, 6, 7)
        val bytes = encode { it.write(PacketType.VIDEO_FRAME, src, offset = 2, length = 4) }
        val p = PacketReader(ByteArrayInputStream(bytes)).read()!!
        assertArrayEquals(byteArrayOf(2, 3, 4, 5), p.payloadCopy())
    }

    @Test
    fun manyPacketsBackToBack() {
        val payloads = (0 until 200).map { randomBytes(it * 37 % 5000, seed = it.toLong()) }
        val bytes = encode { w ->
            payloads.forEachIndexed { i, pl ->
                w.write(PacketType.VIDEO_FRAME, pl, flags = if (i % 30 == 0) PacketFlags.KEY_FRAME else 0, ptsUs = i * 16_667L)
            }
        }
        val reader = PacketReader(ByteArrayInputStream(bytes))
        val packet = Packet()
        payloads.forEachIndexed { i, pl ->
            assertTrue(reader.read(packet))
            assertEquals(i * 16_667L, packet.ptsUs)
            assertEquals(i % 30 == 0, packet.isKeyFrame)
            assertArrayEquals(pl, packet.payloadCopy())
        }
        assertFalse("clean EOF after last packet", reader.read(packet))
        assertEquals(bytes.size.toLong(), reader.bytesRead)
    }

    @Test
    fun partialReadsOneByteAtATime() {
        val payloads = listOf(randomBytes(1), randomBytes(500), randomBytes(0), randomBytes(70_000))
        val bytes = encode { w -> payloads.forEach { w.write(PacketType.VIDEO_FRAME, it) } }

        val reader = PacketReader(TrickleInputStream(bytes, chunk = 1))
        for (pl in payloads) assertArrayEquals(pl, reader.read()!!.payloadCopy())
        assertNull(reader.read())
    }

    @Test
    fun partialReadsIrregularChunks() {
        val payloads = (1..50).map { randomBytes(it * 101, seed = it.toLong()) }
        val bytes = encode { w -> payloads.forEach { w.write(PacketType.AUDIO_FRAME, it, ptsUs = it.size.toLong()) } }

        val reader = PacketReader(IrregularInputStream(bytes))
        for (pl in payloads) {
            val p = reader.read()!!
            assertEquals(pl.size.toLong(), p.ptsUs)
            assertArrayEquals(pl, p.payloadCopy())
        }
        assertNull(reader.read())
    }

    @Test
    fun largeFrameRoundTrip() {
        // Bigger than any realistic 4K keyframe.
        val big = randomBytes(6 * 1024 * 1024)
        val bytes = encode { it.write(PacketType.VIDEO_FRAME, big, flags = PacketFlags.KEY_FRAME) }

        val p = PacketReader(TrickleInputStream(bytes, chunk = 64 * 1024)).read()!!
        assertEquals(big.size, p.length)
        assertTrue(p.isKeyFrame)
        assertArrayEquals(big, p.payloadCopy())
    }

    @Test
    fun maxSizedPayloadIsAccepted() {
        val max = ByteArray(Protocol.MAX_PAYLOAD_SIZE)
        max[max.size - 1] = 0x5A
        val bytes = encode { it.write(PacketType.VIDEO_FRAME, max) }
        val p = PacketReader(ByteArrayInputStream(bytes)).read()!!
        assertEquals(Protocol.MAX_PAYLOAD_SIZE, p.length)
        assertEquals(0x5A.toByte(), p.payload[p.length - 1])
    }

    @Test
    fun writerRejectsOversizedPayload() {
        try {
            encode { it.write(PacketType.VIDEO_FRAME, ByteArray(Protocol.MAX_PAYLOAD_SIZE + 1)) }
            fail("expected ProtocolException")
        } catch (expected: ProtocolException) {
        }
    }

    @Test
    fun readerRejectsOversizedLength() {
        val header = ByteArray(Protocol.HEADER_SIZE)
        header[0] = PacketType.VIDEO_FRAME.code.toByte()
        Bytes.putInt(header, 10, Protocol.MAX_PAYLOAD_SIZE + 1)
        assertThrowsProtocol { PacketReader(ByteArrayInputStream(header)).read() }
    }

    @Test
    fun readerRejectsLengthWithHighBitSet() {
        // u32 0xFFFFFFFF must not be read as -1 and slip through.
        val header = ByteArray(Protocol.HEADER_SIZE)
        header[0] = PacketType.VIDEO_FRAME.code.toByte()
        Bytes.putInt(header, 10, -1)
        assertThrowsProtocol { PacketReader(ByteArrayInputStream(header)).read() }
    }

    @Test
    fun readerHonoursCustomLimit() {
        val bytes = encode { it.write(PacketType.VIDEO_FRAME, ByteArray(2000)) }
        assertThrowsProtocol { PacketReader(ByteArrayInputStream(bytes), maxPayloadSize = 1000).read() }
    }

    @Test
    fun cleanEofOnEmptyStream() {
        assertNull(PacketReader(ByteArrayInputStream(ByteArray(0))).read())
    }

    @Test
    fun truncatedHeaderThrowsEof() {
        val bytes = encode { it.write(PacketType.PING, ByteArray(12)) }
        for (cut in 1 until Protocol.HEADER_SIZE) {
            try {
                PacketReader(ByteArrayInputStream(bytes.copyOf(cut))).read()
                fail("expected EOFException for cut=$cut")
            } catch (expected: EOFException) {
            }
        }
    }

    @Test
    fun truncatedPayloadThrowsEof() {
        val bytes = encode { it.write(PacketType.VIDEO_FRAME, ByteArray(100)) }
        try {
            PacketReader(TrickleInputStream(bytes.copyOf(bytes.size - 1), 7)).read()
            fail("expected EOFException")
        } catch (expected: EOFException) {
        }
    }

    @Test
    fun unknownTypeIsPassedThroughAndStreamStaysInSync() {
        // Simulate a newer peer sending a type we don't know, followed by a known packet.
        val out = ByteArrayOutputStream()
        val header = ByteArray(Protocol.HEADER_SIZE)
        header[0] = 0x55
        Bytes.putInt(header, 10, 3)
        out.write(header); out.write(byteArrayOf(1, 2, 3))
        PacketWriter(out).write(PacketType.BYE, Bye(Bye.Reason.USER_STOPPED).encode())

        val reader = PacketReader(ByteArrayInputStream(out.toByteArray()))
        val unknown = reader.read()!!
        assertNull(unknown.type)
        assertEquals(0x55, unknown.typeCode)
        assertNull(Message.decode(unknown))
        assertEquals(Bye(Bye.Reason.USER_STOPPED), Message.decode(reader.read()!!))
    }

    @Test
    fun packetBufferIsReusedWhenLargeEnough() {
        val bytes = encode { w ->
            w.write(PacketType.VIDEO_FRAME, ByteArray(10_000))
            w.write(PacketType.VIDEO_FRAME, ByteArray(500))
            w.write(PacketType.VIDEO_FRAME, ByteArray(9_000))
        }
        val reader = PacketReader(ByteArrayInputStream(bytes))
        val packet = Packet()
        reader.read(packet)
        val firstBuffer = packet.payload
        reader.read(packet)
        assertSame(firstBuffer, packet.payload)
        assertEquals(500, packet.length)
        reader.read(packet)
        assertSame(firstBuffer, packet.payload)
        assertEquals(9_000, packet.length)
    }

    @Test
    fun writesHeapAndDirectByteBuffers() {
        val data = randomBytes(4096)
        val heap = ByteBuffer.wrap(data, 100, 1000) // position=100, limit=1100
        val direct = ByteBuffer.allocateDirect(data.size).put(data).also { it.position(5); it.limit(2005) }

        val bytes = encode { w ->
            w.write(PacketType.VIDEO_FRAME, heap, ptsUs = 1)
            w.write(PacketType.VIDEO_FRAME, direct, ptsUs = 2)
        }
        // Buffer positions must not be consumed (MediaCodec code relies on that).
        assertEquals(100, heap.position())
        assertEquals(5, direct.position())

        val reader = PacketReader(ByteArrayInputStream(bytes))
        assertArrayEquals(data.copyOfRange(100, 1100), reader.read()!!.payloadCopy())
        assertArrayEquals(data.copyOfRange(5, 2005), reader.read()!!.payloadCopy())
    }

    @Test
    fun concurrentWritersNeverInterleavePackets() {
        val out = ByteArrayOutputStream()
        val writer = PacketWriter(out)
        val threads = (0 until 4).map { t ->
            Thread {
                val payload = ByteArray(3000) { t.toByte() }
                repeat(200) { i -> writer.write(PacketType.VIDEO_FRAME, payload, ptsUs = t * 1000L + i) }
            }
        }
        threads.forEach { it.start() }
        threads.forEach { it.join() }

        val reader = PacketReader(ByteArrayInputStream(out.toByteArray()))
        var count = 0
        while (true) {
            val p = reader.read() ?: break
            val t = (p.ptsUs / 1000).toInt()
            assertTrue("payload of packet from thread $t corrupted", p.payloadCopy().all { it == t.toByte() })
            count++
        }
        assertEquals(800, count)
    }

    private fun assertThrowsProtocol(block: () -> Unit) {
        try {
            block()
            fail("expected ProtocolException")
        } catch (expected: ProtocolException) {
        }
    }
}
