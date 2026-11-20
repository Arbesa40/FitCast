package com.fitcast.protocol

import java.io.ByteArrayInputStream
import java.io.FilterInputStream
import java.io.InputStream

// Simulates a slow TCP connection: each read() returns at most [chunk] bytes, regardless of how many were asked for
class TrickleInputStream(bytes: ByteArray, private val chunk: Int) :
    FilterInputStream(ByteArrayInputStream(bytes)) {
    override fun read(b: ByteArray, off: Int, len: Int): Int =
        super.read(b, off, minOf(len, chunk))
}

// Returns the bytes in a fixed, irregular sequence of read sizes (1, 3, 7, 2, 13, ...)
class IrregularInputStream(bytes: ByteArray) : InputStream() {
    private val src = ByteArrayInputStream(bytes)
    private val sizes = intArrayOf(1, 3, 7, 2, 13, 1, 5, 64, 2, 1000)
    private var i = 0

    override fun read(): Int = src.read()

    override fun read(b: ByteArray, off: Int, len: Int): Int {
        if (len == 0) return 0
        val n = minOf(len, sizes[i++ % sizes.size])
        return src.read(b, off, n)
    }
}
