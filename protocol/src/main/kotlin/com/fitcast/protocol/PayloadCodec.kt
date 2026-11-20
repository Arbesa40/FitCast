package com.fitcast.protocol

import java.nio.charset.StandardCharsets

// Builds a control-message payload
class PayloadWriter(initialCapacity: Int = 64) {
    private var buf = ByteArray(initialCapacity)
    var size: Int = 0
        private set

    private fun ensure(extra: Int) {
        if (size + extra > buf.size) buf = buf.copyOf(maxOf(buf.size * 2, size + extra))
    }

    fun u8(v: Int) = apply {
        require(v in 0..0xFF) { "u8 out of range: $v" }
        ensure(1); buf[size++] = v.toByte()
    }

    fun u16(v: Int) = apply {
        require(v in 0..0xFFFF) { "u16 out of range: $v" }
        ensure(2); buf[size++] = (v ushr 8).toByte(); buf[size++] = v.toByte()
    }

    fun i32(v: Int) = apply { ensure(4); Bytes.putInt(buf, size, v); size += 4 }
    fun i64(v: Long) = apply { ensure(8); Bytes.putLong(buf, size, v); size += 8 }
    fun f32(v: Float) = i32(v.toRawBits())
    fun bool(v: Boolean) = u8(if (v) 1 else 0)

    fun string(s: String) = apply {
        val bytes = s.toByteArray(StandardCharsets.UTF_8)
        require(bytes.size <= 0xFFFF) { "String too long (${bytes.size} bytes)" }
        u16(bytes.size)
        ensure(bytes.size); System.arraycopy(bytes, 0, buf, size, bytes.size); size += bytes.size
    }

    fun bytes(b: ByteArray) = apply {
        i32(b.size)
        ensure(b.size); System.arraycopy(b, 0, buf, size, b.size); size += b.size
    }

    fun stringList(list: List<String>) = apply {
        require(list.size <= 0xFF) { "Too many list entries (${list.size})" }
        u8(list.size)
        list.forEach { string(it) }
    }

    fun toByteArray(): ByteArray = buf.copyOf(size)
}

// Reads a control-message payload written by [PayloadWriter]
class PayloadReader(private val buf: ByteArray, offset: Int = 0, length: Int = buf.size - offset) {
    private var pos = offset
    private val end = offset + length

    init {
        require(offset >= 0 && length >= 0 && end <= buf.size) { "Invalid range" }
    }

    val remaining: Int get() = end - pos

    private fun need(n: Int, what: String) {
        if (n < 0 || remaining < n) {
            throw ProtocolException("Truncated message: needed $n bytes for $what, only $remaining left")
        }
    }

    fun u8(): Int { need(1, "u8"); return buf[pos++].toInt() and 0xFF }

    fun u16(): Int {
        need(2, "u16")
        val v = ((buf[pos].toInt() and 0xFF) shl 8) or (buf[pos + 1].toInt() and 0xFF)
        pos += 2
        return v
    }

    fun i32(): Int { need(4, "i32"); val v = Bytes.getInt(buf, pos); pos += 4; return v }
    fun i64(): Long { need(8, "i64"); val v = Bytes.getLong(buf, pos); pos += 8; return v }
    fun f32(): Float = Float.fromBits(i32())
    fun bool(): Boolean = u8() != 0

    fun string(): String {
        val len = u16()
        need(len, "string")
        val s = String(buf, pos, len, StandardCharsets.UTF_8)
        pos += len
        return s
    }

    fun bytes(): ByteArray {
        val len = i32()
        need(len, "byte array")
        val b = buf.copyOfRange(pos, pos + len)
        pos += len
        return b
    }

    fun stringList(): List<String> {
        val count = u8()
        return List(count) { string() }
    }
}
