package com.fitcast.receiver.util

import android.util.Log

// Logging with one tag per component
object RxLog {
    @Volatile var verboseFrames = false

    fun i(component: String, msg: String) = Log.i("FitCastRx/$component", msg)
    fun w(component: String, msg: String, t: Throwable? = null) = Log.w("FitCastRx/$component", msg, t)
    fun e(component: String, msg: String, t: Throwable? = null) = Log.e("FitCastRx/$component", msg, t)
    inline fun frame(component: String, msg: () -> String) {
        if (verboseFrames) Log.v("FitCastRx/$component", msg())
    }
}
