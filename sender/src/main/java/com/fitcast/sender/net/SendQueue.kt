package com.fitcast.sender.net

import com.fitcast.protocol.BufferPool
import com.fitcast.protocol.PacketFlags
import com.fitcast.protocol.PacketType
import java.nio.ByteBuffer
import java.util.concurrent.TimeUnit
import java.util.concurrent.locks.ReentrantLock
import kotlin.concurrent.withLock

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

    @Volatile var droppedVideo = 0L
        private set

    var onKeyFrameNeeded: (() -> Unit)? = null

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

    fun offerControl(type: PacketType, payload: ByteArray, urgent: Boolean = false) {
        lock.withLock {
            if (closed) return
            val item = Item(type, 0, 0L, payload, payload.size, nanoClock(), pooled = false)
            if (urgent) items.addFirst(item) else items.addLast(item)
            notEmpty.signal()
        }
    }

    fun take(timeoutMs: Long): Item? {
        lock.withLock {
            var remainingNs = TimeUnit.MILLISECONDS.toNanos(timeoutMs)
            while (items.isEmpty() && !closed) {
                if (remainingNs <= 0) return null
                remainingNs = notEmpty.awaitNanos(remainingNs)
            }
            if (closed) return null
            val item = items.removeFirst()
            // Late audio is useless to the TV so skip it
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

    fun backlogMs(): Long = lock.withLock { backlogMsLocked() }

    val size: Int get() = lock.withLock { items.size }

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
