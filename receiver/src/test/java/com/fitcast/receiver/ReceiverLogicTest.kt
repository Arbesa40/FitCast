package com.fitcast.receiver

import com.fitcast.protocol.BufferPool
import com.fitcast.receiver.media.AvSync
import com.fitcast.receiver.media.EncodedFrame
import com.fitcast.receiver.media.FrameQueue
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class ReceiverLogicTest {
    @Test
    fun avSyncRules() {
        assertEquals(AvSync.Decision.Render, AvSync.decide(1_000_000, null))
        assertEquals(AvSync.Decision.Render, AvSync.decide(1_000_000, 1_000_000))
        assertEquals(AvSync.Decision.Render, AvSync.decide(1_015_000, 1_000_000)) // Within 20 ms
        assertEquals(AvSync.Decision.Wait(30_000), AvSync.decide(1_050_000, 1_000_000))
        assertEquals(AvSync.Decision.Render, AvSync.decide(950_000, 1_000_000)) // 50 ms late but still shown
        assertEquals(AvSync.Decision.Drop, AvSync.decide(850_000, 1_000_000)) // 150 ms late so dropped
        assertEquals(AvSync.Decision.Render, AvSync.decide(5_000_000, 1_000_000)) // Clocks disagree
    }

    private val pool = BufferPool()
    private fun frame(ptsMs: Long, key: Boolean) = EncodedFrame(pool.acquire(10), 10, ptsMs * 1000, key, 0)

    @Test
    fun queueWaitsForFirstKeyFrame() {
        val q = FrameQueue(pool)
        q.push(frame(0, false))
        q.push(frame(16, false))
        assertEquals(0, q.size)
        assertEquals(2L, q.dropped)
        q.push(frame(33, true))
        q.push(frame(50, false))
        assertEquals(2, q.size)
        assertTrue(q.poll(0)!!.keyFrame)
    }

    @Test
    fun backlogDropsToNewestKeyFrame() {
        val q = FrameQueue(pool, maxSpanUs = 100_000)
        q.push(frame(0, true))
        for (t in 1..5) q.push(frame(t * 16L, false))
        q.push(frame(100, true)) // Span of 100 ms is not over the limit yet
        assertEquals(7, q.size)
        q.push(frame(116, false)) // Span of 116 ms keeps from the keyframe at 100
        assertEquals(2, q.size)
        assertEquals(100_000L, q.peek()!!.ptsUs)
    }

    @Test
    fun backlogWithoutKeyFrameDropsAllAndAsksForOne() {
        val q = FrameQueue(pool, maxSpanUs = 50_000)
        q.push(frame(0, true))
        var askKey = false
        for (t in 1..10) askKey = askKey || q.push(frame(t * 16L, false))
        assertTrue(askKey)
        assertEquals(0, q.size)
        // P frames are refused until a keyframe arrives
        assertFalse(q.push(frame(200, false)))
        assertEquals(0, q.size)
        q.push(frame(216, true))
        assertEquals(1, q.size)
    }

    @Test
    fun resetRequiresKeyFrameAgain() {
        val q = FrameQueue(pool)
        q.push(frame(0, true))
        q.reset()
        assertNull(q.poll(0))
        q.push(frame(16, false))
        assertEquals(0, q.size)
    }
}
