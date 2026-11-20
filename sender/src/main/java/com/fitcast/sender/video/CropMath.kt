package com.fitcast.sender.video

import kotlin.math.abs
import kotlin.math.roundToInt

// Crop modes offered in the UI
enum class CropMode(val label: String, val aspect: Float?) {
    AUTO("Auto: fit the playing video", null),
    MATCH_TV("Match TV", null),
    R16_9("16:9", 16f / 9f),
    R21_9("21:9", 21f / 9f),
    R4_3("4:3", 4f / 3f),
    NONE("None (full screen)", null);

    companion object {
        fun fromName(name: String?): CropMode = entries.firstOrNull { it.name == name } ?: AUTO
    }
}

// A rectangle in normalised image coordinates: 0..1, origin at the TOP-LEFT of the captured image
data class NormRect(val left: Float, val top: Float, val right: Float, val bottom: Float) {
    val width: Float get() = right - left
    val height: Float get() = bottom - top
    val isFull: Boolean get() = approxEquals(FULL, 0.001f)

    fun approxEquals(other: NormRect, tolerance: Float): Boolean =
        abs(left - other.left) <= tolerance && abs(top - other.top) <= tolerance &&
            abs(right - other.right) <= tolerance && abs(bottom - other.bottom) <= tolerance

    // Linear interpolation towards [to]; t in 0..1
    fun lerp(to: NormRect, t: Float): NormRect = NormRect(
        left + (to.left - left) * t, top + (to.top - top) * t,
        right + (to.right - right) * t, bottom + (to.bottom - bottom) * t,
    )

    // Shrinks the rect by [d] on every side (used as a tiny overscan to hide 1-px bar remnants)
    fun inset(d: Float): NormRect =
        if (width <= 2 * d || height <= 2 * d) this else NormRect(left + d, top + d, right - d, bottom - d)

    // Pixel aspect ratio of this rect inside a source of [srcW] x [srcH] pixels
    fun pixelAspect(srcW: Int, srcH: Int): Float =
        if (height <= 0f || srcH == 0) 0f else (width * srcW) / (height * srcH)

    companion object {
        val FULL = NormRect(0f, 0f, 1f, 1f)
    }
}

// Integer rectangle (x, y from the bottom-left as GL expects; the result is centred so it doesn't matter)
data class Viewport(val x: Int, val y: Int, val width: Int, val height: Int)

// Pure crop/scale arithmetic
object CropMath {
    // Aspect ratios this close are treated as equal (avoids 2-pixel bars from rounding)
    const val ASPECT_TOLERANCE = 0.015f

    // The largest rectangle with pixel aspect [aspect] that fits inside [region] of a [srcW] x [srcH] source, centred in [region]
    fun centerCrop(srcW: Int, srcH: Int, aspect: Float, region: NormRect = NormRect.FULL): NormRect {
        if (srcW <= 0 || srcH <= 0 || aspect <= 0f) return region
        val regionAspect = region.pixelAspect(srcW, srcH)
        if (abs(regionAspect - aspect) / aspect <= ASPECT_TOLERANCE) return region
        return if (regionAspect > aspect) {
            // Region is wider than the target: trim left and right.
            val w = region.width * (aspect / regionAspect)
            val l = region.left + (region.width - w) / 2f
            NormRect(l, region.top, l + w, region.bottom)
        } else {
            // Region is taller than the target: trim top and bottom.
            val h = region.height * (regionAspect / aspect)
            val t = region.top + (region.height - h) / 2f
            NormRect(region.left, t, region.right, t + h)
        }
    }

    // The mode that actually applies for this orientation (portrait → NONE unless AUTO)
    fun effectiveMode(mode: CropMode, srcW: Int, srcH: Int): CropMode =
        if (srcH > srcW && mode != CropMode.AUTO) CropMode.NONE else mode

    // Overscan applied to the detected video edges
    const val CONTENT_OVERSCAN = 0.004f

    // The crop rectangle for [mode]
    fun cropFor(
        mode: CropMode,
        srcW: Int,
        srcH: Int,
        receiverAspect: Float,
        videoRect: NormRect?,
    ): NormRect = when (effectiveMode(mode, srcW, srcH)) {
        CropMode.NONE -> NormRect.FULL
        CropMode.AUTO -> videoRect?.takeUnless { it.isFull }?.inset(CONTENT_OVERSCAN) ?: NormRect.FULL
        CropMode.MATCH_TV -> centerCrop(srcW, srcH, receiverAspect)
        CropMode.R16_9, CropMode.R21_9, CropMode.R4_3 -> centerCrop(srcW, srcH, mode.aspect!!)
    }

    // Where to draw a crop of pixel aspect [contentAspect] inside an output of [outW] x [outH]: as large as possible, centred
    fun fitViewport(contentAspect: Float, outW: Int, outH: Int): Viewport {
        if (contentAspect <= 0f || outW <= 0 || outH <= 0) return Viewport(0, 0, outW, outH)
        val outAspect = outW.toFloat() / outH
        if (abs(contentAspect - outAspect) / outAspect <= ASPECT_TOLERANCE) return Viewport(0, 0, outW, outH)
        return if (contentAspect > outAspect) {
            val h = (outW / contentAspect).roundToInt().coerceIn(1, outH)
            Viewport(0, (outH - h) / 2, outW, h)
        } else {
            val w = (outH * contentAspect).roundToInt().coerceIn(1, outW)
            Viewport((outW - w) / 2, 0, w, outH)
        }
    }

    fun alignDown(value: Int, alignment: Int): Int = if (alignment <= 1) value else (value / alignment) * alignment
}
