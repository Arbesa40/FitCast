package com.fitcast.sender

import com.fitcast.protocol.Protocol
import com.fitcast.sender.net.parseManualAddress
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class ManualAddressTest {

    @Test
    fun hostAndPort() {
        val e = parseManualAddress(" 192.168.1.20:5000 ")!!
        assertEquals("192.168.1.20", e.host)
        assertEquals(5000, e.port)
    }

    @Test
    fun defaultPort() {
        assertEquals(Protocol.DEFAULT_PORT, parseManualAddress("192.168.1.20")!!.port)
    }

    @Test
    fun ipv6() {
        val bare = parseManualAddress("fe80::1")!!
        assertEquals("fe80::1", bare.host)
        assertEquals(Protocol.DEFAULT_PORT, bare.port)
        val bracketed = parseManualAddress("[fe80::1]:5000")!!
        assertEquals("fe80::1", bracketed.host)
        assertEquals(5000, bracketed.port)
        assertEquals(Protocol.DEFAULT_PORT, parseManualAddress("[fe80::1]")!!.port)
        assertNull(parseManualAddress("[]:5000"))
        assertNull(parseManualAddress("[fe80::1]5000"))
    }

    @Test
    fun invalidInput() {
        assertNull(parseManualAddress(""))
        assertNull(parseManualAddress("192.168.1.20:"))
        assertNull(parseManualAddress("192.168.1.20:70000"))
        assertNull(parseManualAddress("my tv:5000"))
    }

    @Test
    fun trustKeyPrefersId() {
        assertEquals("addr:10.0.0.2:47800", parseManualAddress("10.0.0.2")!!.trustKey)
        assertEquals("id:abc", parseManualAddress("10.0.0.2")!!.copy(id = "abc").trustKey)
    }
}
