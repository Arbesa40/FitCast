package com.fitcast.sender.video

import kotlin.math.abs
import kotlin.math.roundToInt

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

// Normalised rect from 0 to 1 with origin at the top left
data class NormRect(val left: Float, val top: Float, val right: Float, val bottom: Float) {
    val width: Float get() = right - left
    val height: Float get() = bottom - top
    val isFull: Boolean get() = approxEquals(FULL, 0.001f)

    fun approxEquals(other: NormRect, tolerance: Float): Boolean =
        abs(left - other.left) <= tolerance && abs(top - other.top) <= tolerance &&
            abs(right - other.right) <= tolerance && abs(bottom - other.bottom) <= tolerance

    fun lerp(to: NormRect, t: Float): NormRect = NormRect(
        left + (to.left - left) * t, top + (to.top - top) * t,
        right + (to.right - right) * t, bottom + (to.bottom - bottom) * t,
    )

    fun inset(d: Float): NormRect =
        if (width <= 2 * d || height <= 2 * d) this else NormRect(left + d, top + d, right - d, bottom - d)

    fun pixelAspect(srcW: Int, srcH: Int): Float =
        if (height <= 0f || srcH == 0) 0f else (width * srcW) / (height * srcH)

    companion object {
        val FULL = NormRect(0f, 0f, 1f, 1f)
    }
}

// GL rect with origin at the bottom left
data class Viewport(val x: Int, val y: Int, val width: Int, val height: Int)

object CropMath {
    // Aspects this close are treated as equal to avoid tiny rounding bars
    const val ASPECT_TOLERANCE = 0.015f

    fun centerCrop(srcW: Int, srcH: Int, aspect: Float, region: NormRect = NormRect.FULL): NormRect {
        if (srcW <= 0 || srcH <= 0 || aspect <= 0f) return region
        val regionAspect = region.pixelAspect(srcW, srcH)
        if (abs(regionAspect - aspect) / aspect <= ASPECT_TOLERANCE) return region
        return if (regionAspect > aspect) {
            val w = region.width * (aspect / regionAspect)
            val l = region.left + (region.width - w) / 2f
            NormRect(l, region.top, l + w, region.bottom)
        } else {
            val h = region.height * (regionAspect / aspect)
            val t = region.top + (region.height - h) / 2f
            NormRect(region.left, t, region.right, t + h)
        }
    }

    fun effectiveMode(mode: CropMode, srcW: Int, srcH: Int): CropMode =
        if (srcH > srcW && mode != CropMode.AUTO) CropMode.NONE else mode

    const val CONTENT_OVERSCAN = 0.004f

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
