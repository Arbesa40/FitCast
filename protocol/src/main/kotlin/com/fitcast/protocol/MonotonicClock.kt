package com.fitcast.protocol

// Single clock for all presentation timestamps and RTT probes
object MonotonicClock {
    fun nowUs(): Long = System.nanoTime() / 1_000L
}
