package com.fitcast.sender.net

import com.fitcast.protocol.BufferPool
import com.fitcast.protocol.PacketFlags
import com.fitcast.protocol.PacketType
import java.nio.ByteBuffer
import java.util.concurrent.TimeUnit
import java.util.concurrent.locks.ReentrantLock
import kotlin.concurrent.withLock

// Outgoing packet queue between the encoders and the socket writer thread
class SendQueue(
    private val maxBacklogMs: Long = 500,
    private val maxAudioAgeMs: Long = 500,
    private val nanoClock: () -> Long = System::nanoTime,
) {
    class Item(
        val type: PacketType,
        val flags: Int,
        val ptsUs: Long,
        val data: ByteArray,
        val length: Int,
        val enqueuedNs: Long,
        val pooled: Boolean,
    )

    private val lock = ReentrantLock()
    private val notEmpty = lock.newCondition()
    private val items = ArrayDeque<Item>()
    private val pool = BufferPool(maxPooled = 32)
    private var waitingForKeyFrame = false
    @Volatile private var closed = false

    // Frames dropped because of congestion (video)
    @Volatile var droppedVideo = 0L
        private set

    // Invoked (outside the lock) when the queue dropped video and needs a fresh keyframe
    var onKeyFrameNeeded: (() -> Unit)? = null

    // Copies [buffer]'s remaining bytes and queues a media frame
    fun offerMedia(type: PacketType, buffer: ByteBuffer, flags: Int, ptsUs: Long): Boolean {
        val len = buffer.remaining()
        val isVideo = type == PacketType.VIDEO_FRAME
        val isKey = PacketFlags.has(flags, PacketFlags.KEY_FRAME)
        var needKey = false
        lock.withLock {
            if (closed) return false
            if (isVideo) {
                if (waitingForKeyFrame && !isKey) {
                    droppedVideo++
                    return false
                }
                if (isKey) waitingForKeyFrame = false
                if (backlogMsLocked() > maxBacklogMs) {
                    dropQueuedMediaLocked()
                    if (!isKey) {
                        waitingForKeyFrame = true
                        needKey = true
                        droppedVideo++
                    }
                }
            }
            if (!(isVideo && needKey)) {
                val arr = pool.acquire(len)
                buffer.duplicate().get(arr, 0, len)
                items.addLast(Item(type, flags, ptsUs, arr, len, nanoClock(), pooled = true))
                notEmpty.signal()
            }
        }
        if (needKey) onKeyFrameNeeded?.invoke()
        return !needKey
    }

    // Queues a control packet (configs, notices, pongs)
    fun offerControl(type: PacketType, payload: ByteArray, urgent: Boolean = false) {
        lock.withLock {
            if (closed) return
            val item = Item(type, 0, 0L, payload, payload.size, nanoClock(), pooled = false)
            if (urgent) items.addFirst(item) else items.addLast(item)
            notEmpty.signal()
        }
    }

    // Blocks until an item is available (or [timeoutMs] passes / the queue is closed)
    fun take(timeoutMs: Long): Item? {
        lock.withLock {
            var remainingNs = TimeUnit.MILLISECONDS.toNanos(timeoutMs)
            while (items.isEmpty() && !closed) {
                if (remainingNs <= 0) return null
                remainingNs = notEmpty.awaitNanos(remainingNs)
            }
            if (closed) return null
            val item = items.removeFirst()
            // Audio that waited too long is useless (the TV would play it late); skip it.
            if (item.type == PacketType.AUDIO_FRAME &&
                TimeUnit.NANOSECONDS.toMillis(nanoClock() - item.enqueuedNs) > maxAudioAgeMs
            ) {
                recycle(item)
                return take(0)
            }
            return item
        }
    }

    fun recycle(item: Item) {
        if (item.pooled) pool.release(item.data)
    }

    // How long the oldest queued item has been waiting, in ms
    fun backlogMs(): Long = lock.withLock { backlogMsLocked() }

    val size: Int get() = lock.withLock { items.size }

    // Drops everything (used when reconnecting: old frames are worthless)
    fun clear() = lock.withLock {
        items.forEach { recycle(it) }
        items.clear()
        waitingForKeyFrame = true
    }

    fun close() = lock.withLock {
        closed = true
        items.forEach { recycle(it) }
        items.clear()
        notEmpty.signalAll()
    }

    private fun backlogMsLocked(): Long {
        val first = items.firstOrNull() ?: return 0
        return TimeUnit.NANOSECONDS.toMillis(nanoClock() - first.enqueuedNs)
    }

    private fun dropQueuedMediaLocked() {
        val it = items.iterator()
        while (it.hasNext()) {
            val item = it.next()
            if (item.type == PacketType.VIDEO_FRAME || item.type == PacketType.AUDIO_FRAME) {
                if (item.type == PacketType.VIDEO_FRAME) droppedVideo++
                recycle(item)
                it.remove()
            }
        }
    }
}
