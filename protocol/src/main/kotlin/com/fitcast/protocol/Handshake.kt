package com.fitcast.protocol

import java.io.EOFException
import java.io.IOException

// Outcome of the sender side of the handshake
sealed class HandshakeResult {
    // Receiver accepted
    data class Accepted(val receiver: Hello, val ack: HelloAck) : HandshakeResult()

    // Receiver refused (wrong code, busy, version mismatch, ...)
    data class Rejected(val ack: HelloAck) : HandshakeResult()
}

// Handshake helpers shared by both apps (see the sequence diagram on [Message])
object Handshake {

    // Sender side: sends [hello] and waits for the receiver's HELLO + HELLO_ACK
    @Throws(IOException::class)
    fun asSender(reader: PacketReader, writer: PacketWriter, hello: Hello): HandshakeResult {
        require(hello.role == Hello.Role.SENDER)
        writer.write(hello)
        var receiverHello: Hello? = null
        val packet = Packet()
        while (true) {
            if (!reader.read(packet)) throw EOFException("Receiver closed the connection during the handshake")
            if (packet.type == PacketType.HELLO_ACK) {
                // HELLO_ACK has a frozen layout, so decode it even if the HELLO version differs.
                val ack = Message.decode(packet) as HelloAck
                return if (ack.status == HelloAck.Status.OK) {
                    val rx = receiverHello ?: throw ProtocolException("Receiver accepted without sending its HELLO")
                    HandshakeResult.Accepted(rx, ack)
                } else {
                    HandshakeResult.Rejected(ack)
                }
            }
            when (val msg = Message.decode(packet)) {
                is Hello -> {
                    if (msg.role != Hello.Role.RECEIVER) throw ProtocolException("Expected a receiver HELLO")
                    receiverHello = msg
                }
                is Ping -> writer.write(Pong(msg.id, msg.sentAtUs, MonotonicClock.nowUs()))
                is Bye -> throw ProtocolException("Receiver ended the connection: ${msg.message.ifEmpty { msg.reason.name }}")
                null -> Unit // unknown packet type from a newer receiver: ignore
                else -> throw ProtocolException("Unexpected ${packet.type} during handshake")
            }
        }
    }

    // Receiver side: reads the sender's HELLO
    @Throws(IOException::class)
    fun readSenderHello(reader: PacketReader, writer: PacketWriter): Hello {
        val packet = Packet()
        if (!reader.read(packet)) throw EOFException("Sender closed the connection before HELLO")
        if (packet.type != PacketType.HELLO) throw ProtocolException("Expected HELLO, got ${packet.type ?: packet.typeCode}")
        try {
            val hello = Message.decode(packet) as Hello
            if (hello.role != Hello.Role.SENDER) throw ProtocolException("Expected a sender HELLO")
            return hello
        } catch (e: ProtocolVersionMismatchException) {
            writer.write(HelloAck(HelloAck.Status.VERSION_MISMATCH, message = e.message ?: "Version mismatch"))
            throw e
        }
    }
}
