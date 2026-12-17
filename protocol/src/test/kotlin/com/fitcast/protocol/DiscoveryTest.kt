package com.fitcast.protocol

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class DiscoveryTest {

    @Test
    fun requestIsRecognised() {
        val req = Discovery.encodeRequest()
        assertTrue(Discovery.isRequest(req, req.size))
        val junk = "hello".toByteArray()
        assertFalse(Discovery.isRequest(junk, junk.size))
    }

    @Test
    fun responseRoundTrip() {
        val bytes = Discovery.encodeResponse("Living room TV", 47800, "abc123")
        val r = Discovery.decodeResponse(bytes, bytes.size)!!
        assertEquals("Living room TV", r.name)
        assertEquals(47800, r.port)
        assertEquals("abc123", r.id)
        assertEquals(Protocol.VERSION, r.version)
    }

    @Test
    fun namesWithNewlinesAndUnicodeSurvive() {
        val bytes = Discovery.encodeResponse("Sebule\nTV 📺", 5000, "id-1!")
        val r = Discovery.decodeResponse(bytes, bytes.size)!!
        assertEquals("Sebule TV 📺", r.name)
        assertEquals("id1", r.id)
    }

    @Test
    fun veryLongNamesAreTrimmed() {
        val bytes = Discovery.encodeResponse("x".repeat(1000), 5000, "id")
        assertTrue(bytes.size < 300)
        assertTrue(Discovery.decodeResponse(bytes, bytes.size)!!.name.length <= 200)
    }

    @Test
    fun trimmingNeverSplitsAnEmoji() {
        val bytes = Discovery.encodeResponse("x".repeat(197) + "📺📺", 5000, "id")
        val name = Discovery.decodeResponse(bytes, bytes.size)!!.name
        // A lone surrogate would be sent as '?'
        assertEquals("x".repeat(197), name)
    }

    @Test
    fun invalidResponsesAreRejected() {
        fun parse(s: String) = s.toByteArray().let { Discovery.decodeResponse(it, it.size) }
        assertNull(parse("FITCAST-HERE\nv=1\nport=99999\nid=a\nname=x"))
        assertNull(parse("FITCAST-HERE\nv=1\nid=a\nname=x"))
        assertNull(parse("SOMETHING\nv=1\nport=1\nid=a\nname=x"))
        assertNull(parse("FITCAST-HERE\nv=1\nport=1\nid=a\nname="))
        assertNull(parse(""))
    }
}
