package com.fitcast.protocol

// The single clock used for all presentation timestamps (video and audio) and RTT probes
object MonotonicClock {
    fun nowUs(): Long = System.nanoTime() / 1_000L
}
