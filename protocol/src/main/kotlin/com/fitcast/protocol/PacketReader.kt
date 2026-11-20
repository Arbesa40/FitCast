package com.fitcast.protocol

import java.io.EOFException
import java.io.IOException
import java.io.InputStream

// Reads framed packets from a stream (normally a TCP socket's input stream)
class PacketReader(
    private val input: InputStream,
    private val maxPayloadSize: Int = Protocol.MAX_PAYLOAD_SIZE,
) {
    private val header = ByteArray(Protocol.HEADER_SIZE)

    // Total bytes read, including headers
    var bytesRead: Long = 0L
        private set

    // Reads the next packet into [into], reusing its payload array when it is big enough
    @Throws(IOException::class)
    fun read(into: Packet): Boolean {
        // Read the first byte separately so we can tell "clean close" from "truncated packet".
        val first = input.read()
        if (first < 0) return false
        header[0] = first.toByte()
        readFully(header, 1, Protocol.HEADER_SIZE - 1, "packet header")

        val typeCode = header[0].toInt() and 0xFF
        val flags = header[1].toInt() and 0xFF
        val ptsUs = Bytes.getLong(header, 2)
        val length = Bytes.getInt(header, 10)

        // `length` is a u32 on the wire; values >= 2^31 show up here as negative Ints.
        if (length < 0 || length > maxPayloadSize) {
            val unsigned = length.toLong() and 0xFFFF_FFFFL
            throw ProtocolException(
                "Packet type 0x${typeCode.toString(16)} announces $unsigned payload bytes " +
                    "(limit $maxPayloadSize). Is something other than FitCast connected?"
            )
        }

        into.ensureCapacity(length)
        readFully(into.payload, 0, length, "payload of ${PacketType.fromCode(typeCode) ?: typeCode}")

        into.typeCode = typeCode
        into.flags = flags
        into.ptsUs = ptsUs
        into.length = length
        bytesRead += Protocol.HEADER_SIZE + length
        return true
    }

    // Convenience variant that allocates a new [Packet]
    @Throws(IOException::class)
    fun read(): Packet? {
        val packet = Packet()
        return if (read(packet)) packet else null
    }

    private fun readFully(buf: ByteArray, offset: Int, length: Int, what: String) {
        var done = 0
        while (done < length) {
            val n = input.read(buf, offset + done, length - done)
            if (n < 0) throw EOFException("Connection closed after $done of $length bytes of $what")
            done += n
        }
    }
}
