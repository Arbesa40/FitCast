package com.fitcast.sender.util

import android.util.Log
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

// Logging with one tag per component ("FitCast/Encoder", "FitCast/Net", ...)
object FcLog {
    @Volatile
    var verboseFrames: Boolean = false

    private const val MAX_LINES = 400
    private val ring = ArrayDeque<String>(MAX_LINES)
    private val timeFormat = SimpleDateFormat("HH:mm:ss.SSS", Locale.US)

    fun d(component: String, msg: String) {
        Log.d(tag(component), msg)
        remember("D", component, msg)
    }

    fun i(component: String, msg: String) {
        Log.i(tag(component), msg)
        remember("I", component, msg)
    }

    fun w(component: String, msg: String, t: Throwable? = null) {
        Log.w(tag(component), msg, t)
        remember("W", component, if (t != null) "$msg: $t" else msg)
    }

    fun e(component: String, msg: String, t: Throwable? = null) {
        Log.e(tag(component), msg, t)
        remember("E", component, if (t != null) "$msg: $t" else msg)
    }

    // Per-frame detail
    fun frame(component: String, msg: () -> String) {
        if (verboseFrames) Log.v(tag(component), msg())
    }

    fun recentLines(): List<String> = synchronized(ring) { ring.toList() }

    private fun tag(component: String) = "FitCast/$component"

    private fun remember(level: String, component: String, msg: String) {
        val line = synchronized(timeFormat) { timeFormat.format(Date()) } + " $level/$component: $msg"
        synchronized(ring) {
            if (ring.size >= MAX_LINES) ring.removeFirst()
            ring.addLast(line)
        }
    }
}
