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

data class DisplaySnapshot(
    val widthPx: Int,
    val heightPx: Int,
    val densityDpi: Int,
    val refreshRateHz: Float,
    val rotation: Int,
    val cutoutInsets: Rect,
) {
    val aspectRatio: Float get() = if (heightPx == 0) 0f else widthPx.toFloat() / heightPx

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
            try {
                val bounds = windowManager.maximumWindowMetrics.bounds
                width = bounds.width()
                height = bounds.height()
            } catch (e: RuntimeException) {
                // Some OEM builds reject non visual contexts so fall back to DisplayMetrics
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
