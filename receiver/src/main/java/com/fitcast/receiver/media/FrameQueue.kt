package com.fitcast.receiver.media

import com.fitcast.protocol.BufferPool
import java.util.concurrent.TimeUnit
import java.util.concurrent.locks.ReentrantLock
import kotlin.concurrent.withLock

// One encoded frame waiting to be decoded
class EncodedFrame(
    val data: ByteArray,
    val length: Int,
    val ptsUs: Long,
    val keyFrame: Boolean,
    val arrivalNs: Long,
)

// Jitter buffer between the network thread and a decoder thread, kept deliberately small
class FrameQueue(
    private val pool: BufferPool,
    @Volatile var maxSpanUs: Long = 150_000,
    private val maxFrames: Int = 120,
) {
    private val lock = ReentrantLock()
    private val notEmpty = lock.newCondition()
    private val frames = ArrayDeque<EncodedFrame>()
    private var waitingForKey = true

    @Volatile var dropped = 0L
        private set

    // Adds a frame
    fun push(frame: EncodedFrame): Boolean = lock.withLock {
        if (waitingForKey && !frame.keyFrame) {
            dropped++
            pool.release(frame.data)
            return false
        }
        if (frame.keyFrame) waitingForKey = false
        frames.addLast(frame)
        notEmpty.signal()
        trimLocked()
    }

    private fun trimLocked(): Boolean {
        val span = spanLocked()
        if (span <= maxSpanUs && frames.size <= maxFrames) return false
        // Keep from the newest keyframe onwards (if it isn't already the head).
        var lastKey = -1
        for (i in frames.indices.reversed()) if (frames[i].keyFrame) { lastKey = i; break }
        if (lastKey > 0) {
            repeat(lastKey) { dropFirstLocked() }
            return false
        }
        if (span > maxSpanUs * 2 || frames.size > maxFrames) {
            while (frames.isNotEmpty()) dropFirstLocked()
            waitingForKey = true
            return true
        }
        return false
    }

    private fun dropFirstLocked() {
        val f = frames.removeFirst()
        dropped++
        pool.release(f.data)
    }

    // Next frame, waiting up to [timeoutMs]
    fun poll(timeoutMs: Long): EncodedFrame? = lock.withLock {
        var remaining = TimeUnit.MILLISECONDS.toNanos(timeoutMs)
        while (frames.isEmpty()) {
            if (remaining <= 0) return null
            remaining = notEmpty.awaitNanos(remaining)
        }
        frames.removeFirst()
    }

    fun peek(): EncodedFrame? = lock.withLock { frames.firstOrNull() }

    // Puts a polled frame back at the head (the decoder had no free input buffer yet)
    fun pushFront(frame: EncodedFrame) = lock.withLock {
        frames.addFirst(frame)
        notEmpty.signal()
    }

    fun recycle(frame: EncodedFrame) = pool.release(frame.data)

    // Drops everything; the next accepted frame must be a keyframe
    fun reset() = lock.withLock {
        while (frames.isNotEmpty()) {
            val f = frames.removeFirst()
            pool.release(f.data)
        }
        waitingForKey = true
        notEmpty.signalAll()
    }

    // PTS distance between the oldest and newest queued frame
    fun spanUs(): Long = lock.withLock { spanLocked() }

    val size: Int get() = lock.withLock { frames.size }

    private fun spanLocked(): Long =
        if (frames.size < 2) 0 else frames.last().ptsUs - frames.first().ptsUs
}
