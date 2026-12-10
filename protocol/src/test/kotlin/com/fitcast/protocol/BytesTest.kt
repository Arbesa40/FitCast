package com.fitcast.protocol

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Test

class BytesTest {

    @Test
    fun intIsBigEndian() {
        val b = ByteArray(4)
        Bytes.putInt(b, 0, 0x01020304)
        assertArrayEquals(byteArrayOf(1, 2, 3, 4), b)
        assertEquals(0x01020304, Bytes.getInt(b, 0))
    }

    @Test
    fun intRoundTripsExtremes() {
        val b = ByteArray(6)
        for (v in intArrayOf(0, -1, Int.MIN_VALUE, Int.MAX_VALUE, 0xFF, 0x80000000.toInt())) {
            Bytes.putInt(b, 2, v)
            assertEquals(v, Bytes.getInt(b, 2))
        }
    }

    @Test
    fun longRoundTripsExtremes() {
        val b = ByteArray(8)
        for (v in longArrayOf(0L, -1L, Long.MIN_VALUE, Long.MAX_VALUE, 0xFFFF_FFFFL, 1L shl 32)) {
            Bytes.putLong(b, 0, v)
            assertEquals(v, Bytes.getLong(b, 0))
        }
    }
}
