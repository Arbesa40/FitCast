package com.fitcast.sender.compat

import android.content.Context
import android.graphics.Rect
import android.hardware.display.DisplayManager
import android.os.Build
import android.os.Handler
import android.util.DisplayMetrics
import android.view.Display
import android.view.Surface
import android.view.WindowManager
import com.fitcast.sender.video.NormRect

// A snapshot of the phone's main display, always read at runtime (nothing hard-coded)
data class DisplaySnapshot(
    // Full display size in the CURRENT rotation, including system bars and cutout areas
    val widthPx: Int,
    val heightPx: Int,
    val densityDpi: Int,
    val refreshRateHz: Float,
    // Surface.ROTATION_0 / 90 / 180 / 270
    val rotation: Int,
    // Cutout safe insets in pixels for the current rotation (all 0 if no cutout)
    val cutoutInsets: Rect,
) {
    val isLandscape: Boolean get() = widthPx > heightPx
    val aspectRatio: Float get() = if (heightPx == 0) 0f else widthPx.toFloat() / heightPx

    // The part of the screen that can contain app content: the full screen minus cutout bands
    val safeRegion: NormRect
        get() = if (widthPx == 0 || heightPx == 0) NormRect.FULL else NormRect(
            cutoutInsets.left.toFloat() / widthPx,
            cutoutInsets.top.toFloat() / heightPx,
            1f - cutoutInsets.right.toFloat() / widthPx,
            1f - cutoutInsets.bottom.toFloat() / heightPx,
        )

    fun describe(): String {
        val rot = when (rotation) {
            Surface.ROTATION_90 -> "90°"; Surface.ROTATION_180 -> "180°"; Surface.ROTATION_270 -> "270°"; else -> "0°"
        }
        return "${widthPx}x$heightPx (${"%.3f".format(aspectRatio)}:1), ${densityDpi}dpi, " +
            "${"%.1f".format(refreshRateHz)}Hz, rotation $rot, cutout insets " +
            "L${cutoutInsets.left} T${cutoutInsets.top} R${cutoutInsets.right} B${cutoutInsets.bottom}"
    }
}

// Reads display metrics: WindowManager.maximumWindowMetrics on API 30+, Display.getRealMetrics before that
class DisplayMetricsReader(context: Context) {
    private val appContext = context.applicationContext
    private val displayManager = appContext.getSystemService(DisplayManager::class.java)
    private val windowManager = appContext.getSystemService(WindowManager::class.java)

    private val display: Display?
        get() = displayManager.getDisplay(Display.DEFAULT_DISPLAY)

    fun read(): DisplaySnapshot {
        val d = display
        val rotation = d?.rotation ?: Surface.ROTATION_0
        val refresh = d?.refreshRate ?: 60f
        val density = appContext.resources.configuration.densityDpi

        var width = 0
        var height = 0
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            // maximumWindowMetrics = the whole display area in the current rotation
            try {
                val bounds = windowManager.maximumWindowMetrics.bounds
                width = bounds.width()
                height = bounds.height()
            } catch (e: RuntimeException) {
                // Some OEM builds are strict about non-visual contexts; fall through to DisplayMetrics.
            }
        }
        if (width <= 0 || height <= 0) {
            val dm = DisplayMetrics()
            @Suppress("DEPRECATION")
            d?.getRealMetrics(dm)
            width = dm.widthPixels
            height = dm.heightPixels
        }

        val insets = Rect()
        d?.cutout?.let { cutout ->
            insets.set(cutout.safeInsetLeft, cutout.safeInsetTop, cutout.safeInsetRight, cutout.safeInsetBottom)
        }
        return DisplaySnapshot(width, height, density, refresh, rotation, insets)
    }

    // Calls [onChange] (on [handler]'s thread) whenever the default display changes: rotation, resolution switch, fold/unfold
    fun listen(handler: Handler, onChange: (DisplaySnapshot) -> Unit): () -> Unit {
        var last = read()
        val listener = object : DisplayManager.DisplayListener {
            override fun onDisplayAdded(displayId: Int) {}
            override fun onDisplayRemoved(displayId: Int) {}
            override fun onDisplayChanged(displayId: Int) {
                if (displayId != Display.DEFAULT_DISPLAY) return
                val now = read()
                if (now != last) {
                    last = now
                    onChange(now)
                }
            }
        }
        displayManager.registerDisplayListener(listener, handler)
        return { displayManager.unregisterDisplayListener(listener) }
    }
}
