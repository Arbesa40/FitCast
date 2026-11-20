package com.fitcast.sender.video

// Result of analysing one downscaled frame
sealed class Detection {
    // The whole search region is (near) black: a dark scene, a paused player or a protected app
    data object AllBlack : Detection()

    // Visible content occupies [rect] (normalised, top-left origin)
    data class Content(val rect: NormRect) : Detection()
}

// Finds uniform near-black borders (letterbox / pillarbox bars) in a small RGBA frame
class BlackBarDetector(
    private val lumaThreshold: Int = 28,
    private val maxBrightFraction: Float = 0.02f,
    // Bars thinner than this (fraction of the frame, ~1 grid cell) are ignored
    private val minBarFraction: Float = 0.004f,
) {
    private var luma = IntArray(0)

    // the returned rect is always inside it
    fun detect(
        rgba: ByteArray,
        width: Int,
        height: Int,
        bottomUp: Boolean,
        searchRegion: NormRect = NormRect.FULL,
    ): Detection {
        require(rgba.size >= width * height * 4) { "Buffer too small" }
        if (luma.size < width * height) luma = IntArray(width * height)

        // Convert to luma with row 0 = top of the image.
        for (y in 0 until height) {
            val srcRow = if (bottomUp) height - 1 - y else y
            var s = srcRow * width * 4
            var d = y * width
            for (x in 0 until width) {
                val r = rgba[s].toInt() and 0xFF
                val g = rgba[s + 1].toInt() and 0xFF
                val b = rgba[s + 2].toInt() and 0xFF
                luma[d++] = (r * 77 + g * 150 + b * 29) shr 8 // BT.601 approximation
                s += 4
            }
        }

        val x0 = (searchRegion.left * width).toInt().coerceIn(0, width - 1)
        val x1 = (searchRegion.right * width).toInt().coerceIn(x0 + 1, width) // exclusive
        val y0 = (searchRegion.top * height).toInt().coerceIn(0, height - 1)
        val y1 = (searchRegion.bottom * height).toInt().coerceIn(y0 + 1, height)

        var top = y0
        while (top < y1 && isDarkRow(top, x0, x1, width)) top++
        if (top == y1) return Detection.AllBlack
        var bottom = y1 - 1
        while (bottom > top && isDarkRow(bottom, x0, x1, width)) bottom--
        var left = x0
        while (left < x1 && isDarkCol(left, top, bottom + 1, width)) left++
        var right = x1 - 1
        while (right > left && isDarkCol(right, top, bottom + 1, width)) right--

        val region = searchRegion
        var l = left.toFloat() / width
        var t = top.toFloat() / height
        var r = (right + 1).toFloat() / width
        var b = (bottom + 1).toFloat() / height
        // Snap thin bars (rounding noise, a 1-px border) back to the region edge.
        if (l - region.left < minBarFraction) l = region.left
        if (t - region.top < minBarFraction) t = region.top
        if (region.right - r < minBarFraction) r = region.right
        if (region.bottom - b < minBarFraction) b = region.bottom
        return Detection.Content(NormRect(l, t, r, b))
    }

    private fun isDarkRow(y: Int, x0: Int, x1: Int, width: Int): Boolean {
        val allowed = ((x1 - x0) * maxBrightFraction).toInt()
        var bright = 0
        val base = y * width
        for (x in x0 until x1) if (luma[base + x] > lumaThreshold && ++bright > allowed) return false
        return true
    }

    private fun isDarkCol(x: Int, y0: Int, y1: Int, width: Int): Boolean {
        val allowed = ((y1 - y0) * maxBrightFraction).toInt()
        var bright = 0
        for (y in y0 until y1) if (luma[y * width + x] > lumaThreshold && ++bright > allowed) return false
        return true
    }
}

// Turns noisy per-check detections into stable crop decisions
class AutoCropStabilizer(
    private val requiredStableChecks: Int = 2,
    private val blackChecksForNotice: Int = 2,
    private val tolerance: Float = 0.02f,
) {
    var applied: NormRect? = null
        private set
    private var candidate: NormRect? = null
    private var candidateCount = 0
    private var blackCount = 0

    // True while frames have been completely black for a while (likely FLAG_SECURE / DRM)
    val blackScreen: Boolean get() = blackCount >= blackChecksForNotice

    // Feeds one detection
    fun feed(detection: Detection): NormRect? {
        when (detection) {
            is Detection.AllBlack -> {
                blackCount++
                return null
            }
            is Detection.Content -> {
                blackCount = 0
                val rect = detection.rect
                val current = applied
                if (current != null && current.approxEquals(rect, tolerance)) {
                    candidate = null; candidateCount = 0
                    return null
                }
                val c = candidate
                if (c != null && c.approxEquals(rect, tolerance)) candidateCount++ else {
                    candidate = rect; candidateCount = 1
                }
                if (candidateCount >= requiredStableChecks) {
                    applied = rect
                    candidate = null; candidateCount = 0
                    return rect
                }
                return null
            }
        }
    }

    fun reset() {
        applied = null; candidate = null; candidateCount = 0; blackCount = 0
    }
}

// Smoothly animates crop changes (ease-in-out) so the TV picture doesn't jump
class CropAnimator(private val durationMs: Long = 350L) {
    private var from = NormRect.FULL
    private var to = NormRect.FULL
    private var startMs = 0L

    // Starts moving from the current value at [nowMs] towards [target]
    fun setTarget(target: NormRect, nowMs: Long, animate: Boolean = true) {
        if (target == to) return
        from = if (animate) value(nowMs) else target
        to = target
        startMs = nowMs
    }

    fun value(nowMs: Long): NormRect {
        val t = ((nowMs - startMs).toFloat() / durationMs).coerceIn(0f, 1f)
        val eased = t * t * (3f - 2f * t)
        return from.lerp(to, eased)
    }

    fun isAnimating(nowMs: Long): Boolean = nowMs - startMs < durationMs && from != to
    val target: NormRect get() = to
}
