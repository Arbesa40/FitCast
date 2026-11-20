package com.fitcast.sender

import com.fitcast.protocol.PacketFlags
import com.fitcast.protocol.PacketType
import com.fitcast.sender.net.SendQueue
import com.fitcast.sender.net.parseManualAddress
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.nio.ByteBuffer

class SendQueueTest {
    private var now = 0L
    private fun q() = SendQueue(maxBacklogMs = 500, maxAudioAgeMs = 500, nanoClock = { now })
    private fun buf(n: Int) = ByteBuffer.wrap(ByteArray(n) { it.toByte() })
    private fun ms(v: Long) { now = v * 1_000_000 }

    @Test
    fun fifoAndBacklog() {
        val q = q()
        ms(0); q.offerMedia(PacketType.VIDEO_FRAME, buf(10), PacketFlags.KEY_FRAME, 1)
        ms(100); q.offerMedia(PacketType.VIDEO_FRAME, buf(10), 0, 2)
        ms(150)
        assertEquals(150L, q.backlogMs())
        assertEquals(1L, q.take(0)!!.ptsUs)
        assertEquals(50L, q.backlogMs())
        assertEquals(2L, q.take(0)!!.ptsUs)
        assertNull(q.take(0))
    }

    @Test
    fun copiesBufferWithoutMovingPosition() {
        val q = q()
        val b = buf(100).also { it.position(10) }
        q.offerMedia(PacketType.VIDEO_FRAME, b, PacketFlags.KEY_FRAME, 0)
        assertEquals(10, b.position())
        val item = q.take(0)!!
        assertEquals(90, item.length)
        assertEquals(10.toByte(), item.data[0])
    }

    @Test
    fun congestionDropsVideoAndRequestsKeyFrame() {
        val q = q()
        var keyRequests = 0
        q.onKeyFrameNeeded = { keyRequests++ }
        ms(0); q.offerMedia(PacketType.VIDEO_FRAME, buf(10), PacketFlags.KEY_FRAME, 0)
        q.offerControl(PacketType.VIDEO_CONFIG, ByteArray(3))
        for (i in 1..5) { ms(i * 100L); q.offerMedia(PacketType.VIDEO_FRAME, buf(10), 0, i.toLong()) }
        ms(700)
        assertFalse(q.offerMedia(PacketType.VIDEO_FRAME, buf(10), 0, 7))
        assertEquals(1, keyRequests)
        // Only the control packet survives.
        assertEquals(1, q.size)
        assertEquals(PacketType.VIDEO_CONFIG, q.take(0)!!.type)
        // Non-key frames are refused until the keyframe arrives.
        assertFalse(q.offerMedia(PacketType.VIDEO_FRAME, buf(10), 0, 8))
        assertTrue(q.offerMedia(PacketType.VIDEO_FRAME, buf(10), PacketFlags.KEY_FRAME, 9))
        assertTrue(q.offerMedia(PacketType.VIDEO_FRAME, buf(10), 0, 10))
        // 6 queued video dropped + the frame that triggered the drop + 1 refused P-frame.
        assertEquals(8L, q.droppedVideo)
    }

    @Test
    fun urgentControlJumpsAhead() {
        val q = q()
        q.offerMedia(PacketType.VIDEO_FRAME, buf(10), PacketFlags.KEY_FRAME, 0)
        q.offerControl(PacketType.PING, ByteArray(12), urgent = true)
        assertEquals(PacketType.PING, q.take(0)!!.type)
    }

    @Test
    fun staleAudioIsSkipped() {
        val q = q()
        ms(0); q.offerMedia(PacketType.AUDIO_FRAME, buf(10), 0, 1)
        ms(10); q.offerMedia(PacketType.AUDIO_FRAME, buf(10), 0, 2)
        ms(505)
        assertEquals(2L, q.take(0)!!.ptsUs)
    }

    @Test
    fun manualAddressParsing() {
        assertEquals(47800, parseManualAddress("192.168.1.20")!!.port)
        val ep = parseManualAddress(" 10.0.0.5:5000 ")!!
        assertEquals("10.0.0.5", ep.host); assertEquals(5000, ep.port)
        assertNull(parseManualAddress(""))
        assertNull(parseManualAddress("10.0.0.5:abc"))
        assertNull(parseManualAddress("10.0.0.5:70000"))
    }
}
