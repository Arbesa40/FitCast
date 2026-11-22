package com.fitcast.protocol

// Thread safe pool of byte arrays for passing encoded frames between threads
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
        return ByteArray(minSize + (minSize shr 2) + 64)
    }

    fun release(buffer: ByteArray) {
        synchronized(free) {
            if (free.size < maxPooled) {
                free.addLast(buffer)
            } else {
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
