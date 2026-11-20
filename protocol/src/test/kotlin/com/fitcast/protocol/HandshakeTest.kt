package com.fitcast.protocol

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test
import java.io.PipedInputStream
import java.io.PipedOutputStream
import kotlin.concurrent.thread

class HandshakeTest {

    private class Pipe {
        private val senderOut = PipedOutputStream()
        private val receiverIn = PipedInputStream(senderOut, 1 shl 16)
        private val receiverOut = PipedOutputStream()
        private val senderIn = PipedInputStream(receiverOut, 1 shl 16)
        val senderReader = PacketReader(senderIn)
        val senderWriter = PacketWriter(senderOut)
        val receiverReader = PacketReader(receiverIn)
        val receiverWriter = PacketWriter(receiverOut)
    }

    private val senderHello = Hello(
        role = Hello.Role.SENDER, deviceName = "Phone", deviceModel = "x", pairingCode = "1234",
        display = DisplayInfo(1080, 2400, 420, 120f), videoLimits = VideoLimits(1920, 1080, 60),
        videoCodecs = listOf("video/avc"), audioCodecs = listOf("audio/mp4a-latm"),
    )
    private val receiverHello = Hello(
        role = Hello.Role.RECEIVER, deviceName = "TV", deviceModel = "y",
        display = DisplayInfo(1920, 1080, 320, 60f), videoLimits = VideoLimits(1920, 1080, 60),
        videoCodecs = listOf("video/avc"), audioCodecs = listOf("audio/mp4a-latm"),
    )

    @Test
    fun acceptedHandshake() {
        val p = Pipe()
        val rx = thread {
            val hello = Handshake.readSenderHello(p.receiverReader, p.receiverWriter)
            assertEquals("1234", hello.pairingCode)
            p.receiverWriter.write(Ping(1, 5))
            p.receiverWriter.write(receiverHello)
            p.receiverWriter.write(HelloAck(HelloAck.Status.OK, pairingToken = "tok"))
            // The sender answers the early ping.
            val pong = Message.decode(p.receiverReader.read()!!) as Pong
            assertEquals(1, pong.id)
        }
        val result = Handshake.asSender(p.senderReader, p.senderWriter, senderHello)
        rx.join()
        assertTrue(result is HandshakeResult.Accepted)
        result as HandshakeResult.Accepted
        assertEquals(receiverHello, result.receiver)
        assertEquals("tok", result.ack.pairingToken)
    }

    @Test
    fun rejectedHandshake() {
        val p = Pipe()
        val rx = thread {
            Handshake.readSenderHello(p.receiverReader, p.receiverWriter)
            p.receiverWriter.write(HelloAck(HelloAck.Status.BAD_PAIRING_CODE, message = "Wrong code"))
        }
        val result = Handshake.asSender(p.senderReader, p.senderWriter, senderHello)
        rx.join()
        assertEquals(HelloAck.Status.BAD_PAIRING_CODE, (result as HandshakeResult.Rejected).ack.status)
    }

    @Test
    fun versionMismatchIsAnsweredByReceiver() {
        val p = Pipe()
        val rx = thread {
            try {
                Handshake.readSenderHello(p.receiverReader, p.receiverWriter)
                fail("expected mismatch")
            } catch (expected: ProtocolVersionMismatchException) {
            }
        }
        val result = Handshake.asSender(p.senderReader, p.senderWriter, senderHello.copy(protocolVersion = 99))
        rx.join()
        assertEquals(HelloAck.Status.VERSION_MISMATCH, (result as HandshakeResult.Rejected).ack.status)
    }

    @Test
    fun bufferPoolReusesArrays() {
        val pool = BufferPool(maxPooled = 2)
        val a = pool.acquire(1000)
        assertTrue(a.size >= 1000)
        pool.release(a)
        val b = pool.acquire(900)
        assertTrue(a === b)
        pool.release(ByteArray(10)); pool.release(ByteArray(20)); pool.release(ByteArray(5000))
        assertEquals(2, pool.pooledCount)
        assertTrue(pool.acquire(4000).size >= 4000)
    }
}
