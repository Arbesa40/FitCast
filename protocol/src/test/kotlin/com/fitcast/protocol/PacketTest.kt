package com.fitcast.protocol

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class PacketTest {

    @Test
    fun typeLookup() {
        assertEquals(PacketType.VIDEO_FRAME, Packet(typeCode = 0x11).type)
        assertNull(Packet(typeCode = 0x99).type)
        assertNull(PacketType.fromCode(-1))
        assertNull(PacketType.fromCode(256))
    }

    @Test
    fun keyFrameFlag() {
        assertTrue(Packet(flags = PacketFlags.KEY_FRAME).isKeyFrame)
        assertFalse(Packet(flags = 0x02).isKeyFrame)
    }

    @Test
    fun payloadCopyUsesLength() {
        val p = Packet(payload = byteArrayOf(1, 2, 3, 4), length = 2)
        assertArrayEquals(byteArrayOf(1, 2), p.payloadCopy())
    }

    @Test
    fun ensureCapacityGrowsAndKeepsLargeBuffers() {
        val p = Packet()
        p.ensureCapacity(100)
        assertTrue(p.payload.size >= 100)
        val buf = p.payload
        p.ensureCapacity(50)
        assertTrue(buf === p.payload)
    }

    @Test
    fun toStringNamesUnknownTypes() {
        assertEquals("Packet(type=0x99, flags=0x01, ptsUs=5, length=0)", Packet(typeCode = 0x99, flags = 1, ptsUs = 5).toString())
        assertTrue(Packet(typeCode = 0x30).toString().startsWith("Packet(type=PING"))
    }
}
