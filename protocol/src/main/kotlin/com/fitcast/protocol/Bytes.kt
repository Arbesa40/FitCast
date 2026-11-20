package com.fitcast.protocol

// Big-endian helpers for reading/writing integers in a ByteArray without allocating
internal object Bytes {
    fun putInt(b: ByteArray, i: Int, v: Int) {
        b[i] = (v ushr 24).toByte()
        b[i + 1] = (v ushr 16).toByte()
        b[i + 2] = (v ushr 8).toByte()
        b[i + 3] = v.toByte()
    }

    fun putLong(b: ByteArray, i: Int, v: Long) {
        putInt(b, i, (v ushr 32).toInt())
        putInt(b, i + 4, v.toInt())
    }

    fun getInt(b: ByteArray, i: Int): Int =
        ((b[i].toInt() and 0xFF) shl 24) or
            ((b[i + 1].toInt() and 0xFF) shl 16) or
            ((b[i + 2].toInt() and 0xFF) shl 8) or
            (b[i + 3].toInt() and 0xFF)

    fun getLong(b: ByteArray, i: Int): Long =
        (getInt(b, i).toLong() shl 32) or (getInt(b, i + 4).toLong() and 0xFFFF_FFFFL)
}
