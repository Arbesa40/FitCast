package com.fitcast.protocol

// A tiny thread-safe pool of byte arrays, used to move encoded frames between threads without allocating a new array per frame
class BufferPool(private val maxPooled: Int = 24) {
    private val free = ArrayDeque<ByteArray>()

    fun acquire(minSize: Int): ByteArray {
        synchronized(free) {
            val it = free.iterator()
            while (it.hasNext()) {
                val b = it.next()
                if (b.size >= minSize) {
                    it.remove()
                    return b
                }
            }
        }
        // Headroom so the next slightly larger frame can reuse this array.
        return ByteArray(minSize + (minSize shr 2) + 64)
    }

    fun release(buffer: ByteArray) {
        synchronized(free) {
            if (free.size < maxPooled) {
                free.addLast(buffer)
            } else {
                // Keep the larger arrays: drop the smallest pooled one if this one is bigger.
                val smallest = free.minByOrNull { it.size } ?: return
                if (smallest.size < buffer.size) {
                    free.remove(smallest)
                    free.addLast(buffer)
                }
            }
        }
    }

    val pooledCount: Int get() = synchronized(free) { free.size }
}
