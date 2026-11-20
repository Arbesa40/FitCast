package com.fitcast.protocol

import java.io.IOException
import java.io.OutputStream
import java.nio.ByteBuffer

// Writes framed packets to a stream (normally a TCP socket's output stream)
class PacketWriter(private val out: OutputStream) {
    private val lock = Any()
    private val header = ByteArray(Protocol.HEADER_SIZE)

    // Scratch array for copying direct ByteBuffers (MediaCodec output buffers) without per-frame allocation
    private var scratch = ByteArray(0)

    // Total bytes written, including headers
    @Volatile
    var bytesWritten: Long = 0L
        private set

    // Writes one packet whose payload is `payload[offset until offset + length]`
    @Throws(IOException::class)
    fun write(
        type: PacketType,
        payload: ByteArray = Packet.EMPTY,
        offset: Int = 0,
        length: Int = payload.size - offset,
        flags: Int = 0,
        ptsUs: Long = 0L,
        flush: Boolean = true,
    ) {
        require(offset >= 0 && length >= 0 && offset + length <= payload.size) {
            "Invalid payload range offset=$offset length=$length size=${payload.size}"
        }
        checkPayloadSize(length)
        synchronized(lock) {
            writeHeader(type.code, flags, ptsUs, length)
            out.write(header)
            if (length > 0) out.write(payload, offset, length)
            if (flush) out.flush()
            bytesWritten += Protocol.HEADER_SIZE + length
        }
    }

    // Writes one packet whose payload is the remaining bytes of [buffer] (position..limit)
    @Throws(IOException::class)
    fun write(
        type: PacketType,
        buffer: ByteBuffer,
        flags: Int = 0,
        ptsUs: Long = 0L,
        flush: Boolean = true,
    ) {
        val length = buffer.remaining()
        checkPayloadSize(length)
        synchronized(lock) {
            writeHeader(type.code, flags, ptsUs, length)
            out.write(header)
            if (length > 0) {
                if (buffer.hasArray()) {
                    out.write(buffer.array(), buffer.arrayOffset() + buffer.position(), length)
                } else {
                    if (scratch.size < length) scratch = ByteArray(length + (length shr 1))
                    buffer.duplicate().get(scratch, 0, length)
                    out.write(scratch, 0, length)
                }
            }
            if (flush) out.flush()
            bytesWritten += Protocol.HEADER_SIZE + length
        }
    }

    // Encodes and writes a control [Message]
    @Throws(IOException::class)
    fun write(message: Message, flush: Boolean = true) {
        val bytes = message.encode()
        write(message.type, bytes, 0, bytes.size, flags = 0, ptsUs = 0L, flush = flush)
    }

    @Throws(IOException::class)
    fun flush() = synchronized(lock) { out.flush() }

    private fun checkPayloadSize(length: Int) {
        if (length > Protocol.MAX_PAYLOAD_SIZE) {
            throw ProtocolException("Payload of $length bytes exceeds the ${Protocol.MAX_PAYLOAD_SIZE}-byte limit")
        }
    }

    // Fills [header] in place
    private fun writeHeader(typeCode: Int, flags: Int, ptsUs: Long, length: Int) {
        header[0] = typeCode.toByte()
        header[1] = flags.toByte()
        Bytes.putLong(header, 2, ptsUs)
        Bytes.putInt(header, 10, length)
    }
}
