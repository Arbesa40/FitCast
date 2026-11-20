package com.fitcast.sender.video

import kotlin.math.abs

// Finds where the video is playing on the phone screen, so AUTO mode can send exactly that area
class VideoRegionDetector(
    // Luma change (0-255) that counts as "moved" (compression noise in still areas stays below it)
    private val diffThreshold: Int = 12,
    // Per-sample decay of the motion score; 0.97 ≈ remembers the last ~30 samples (~8 s at 4 Hz)
    private val decay: Float = 0.97f,
    // ~3 s of samples before the first estimate, so brief animations (e.g. app transitions) have faded
    private val minSamples: Int = 12,
    // Landscape: the video must be at least this fraction of the screen in both directions
    private val minSizeFraction: Float = 0.3f,
    // Share of the area whose pixels changed at least once recently
    private val minFill: Float = 0.6f,
    // Portrait: only a full-width player counts (no animated ads, icons or scrolling feeds)
    private val portraitMinWidth: Float = 0.9f,
    // Portrait: the player must be landscape-shaped (width / height, in pixels)
    private val portraitMinAspect: Float = 1.2f,
    private val darkLuma: Int = 28,
) {
    sealed class Result {
        // Not enough samples yet (just started, or the capture size changed)
        data object NotReady : Result()

        // Nothing is moving: paused video, static screen
        data object NoMotion : Result()

        // Things move, but not like a video (spinner, animated ad, scrolling feed)
        data object NotVideo : Result()

        // The moving (video) area, normalised, top-left origin
        data class Region(val rect: NormRect) : Result()
    }

    private var w = 0
    private var h = 0
    private var cur = IntArray(0)
    private var prev = IntArray(0)
    private var score = FloatArray(0)
    // Decaying maximum brightness per pixel: stays low only where the screen has been black for ~10 s
    private var brightMem = FloatArray(0)
    private var samples = 0
    private var colScore = FloatArray(0)
    private var rowScore = FloatArray(0)

    fun reset() {
        samples = 0
        w = 0
        h = 0
    }

    // Feeds one RGBA frame of [width] x [height]
    fun feed(rgba: ByteArray, width: Int, height: Int, bottomUp: Boolean, searchRegion: NormRect = NormRect.FULL): Result {
        require(rgba.size >= width * height * 4) { "Buffer too small" }
        if (width != w || height != h) {
            w = width; h = height
            cur = IntArray(w * h); prev = IntArray(w * h); score = FloatArray(w * h); brightMem = FloatArray(w * h)
            colScore = FloatArray(w); rowScore = FloatArray(h)
            samples = 0
        }
        for (y in 0 until h) {
            val srcRow = if (bottomUp) h - 1 - y else y
            var s = srcRow * w * 4
            var d = y * w
            for (x in 0 until w) {
                val r = rgba[s].toInt() and 0xFF
                val g = rgba[s + 1].toInt() and 0xFF
                val b = rgba[s + 2].toInt() and 0xFF
                cur[d++] = (r * 77 + g * 150 + b * 29) shr 8
                s += 4
            }
        }

        val x0 = (searchRegion.left * w).toInt().coerceIn(0, w - 1)
        val x1 = (searchRegion.right * w).toInt().coerceIn(x0 + 1, w)
        val y0 = (searchRegion.top * h).toInt().coerceIn(0, h - 1)
        val y1 = (searchRegion.bottom * h).toInt().coerceIn(y0 + 1, h)

        for (i in 0 until w * h) {
            val l = cur[i].toFloat()
            brightMem[i] = if (samples == 0) l else maxOf(l, brightMem[i] * BRIGHT_DECAY)
        }
        if (samples > 0) {
            for (y in 0 until h) for (x in 0 until w) {
                val i = y * w + x
                val inside = x in x0 until x1 && y in y0 until y1
                score[i] = if (!inside) 0f else {
                    val moved = abs(cur[i] - prev[i]) > diffThreshold
                    score[i] * decay + if (moved) 1f else 0f
                }
            }
        }
        val t = prev; prev = cur; cur = t
        samples++
        if (samples < minSamples) return Result.NotReady
        // `prev` now holds the newest frame's luma.
        return evaluate(x0, x1, y0, y1, prev)
    }

    private fun evaluate(rx0: Int, rx1: Int, ry0: Int, ry1: Int, luma: IntArray): Result {
        // 1) Columns.
        var maxCol = 0f
        for (x in 0 until w) {
            var sum = 0f
            for (y in ry0 until ry1) sum += score[y * w + x]
            colScore[x] = sum
            if (sum > maxCol) maxCol = sum
        }
        // Need some pixels in the busiest column changing on most samples.
        if (maxCol < (ry1 - ry0) * 0.15f) return Result.NoMotion
        val (cx0, cx1) = longestRun(colScore, rx0, rx1, maxCol * 0.25f) ?: return Result.NoMotion

        // 2) Rows, only inside the chosen columns.
        var maxRow = 0f
        for (y in 0 until h) {
            var sum = 0f
            if (y in ry0 until ry1) for (x in cx0..cx1) sum += score[y * w + x]
            rowScore[y] = sum
            if (sum > maxRow) maxRow = sum
        }
        val (cy0, cy1) = longestRun(rowScore, ry0, ry1, maxRow * 0.25f) ?: return Result.NoMotion

        if ((cx1 - cx0 + 1) < (rx1 - rx0) * 0.15f || (cy1 - cy0 + 1) < (ry1 - ry0) * 0.15f) {
            return Result.NotVideo
        }

        // 3) Snap edges to the real video border
        var l = cx0; var r = cx1; var top = cy0; var b = cy1
        val colGrow = maxCol * 0.05f
        val rowGrow = maxRow * 0.05f
        repeat(4) { if (l > rx0 && colScore[l - 1] >= colGrow && !darkCol(l - 1, top, b, luma)) l-- }
        repeat(4) { if (r < rx1 - 1 && colScore[r + 1] >= colGrow && !darkCol(r + 1, top, b, luma)) r++ }
        repeat(4) { if (top > ry0 && rowScore[top - 1] >= rowGrow && !darkRow(top - 1, l, r, luma)) top-- }
        repeat(4) { if (b < ry1 - 1 && rowScore[b + 1] >= rowGrow && !darkRow(b + 1, l, r, luma)) b++ }
        repeat(2) { if (l < r && darkCol(l, top, b, luma)) l++ }
        repeat(2) { if (r > l && darkCol(r, top, b, luma)) r-- }
        repeat(2) { if (top < b && darkRow(top, l, r, luma)) top++ }
        repeat(2) { if (b > top && darkRow(b, l, r, luma)) b-- }

        if (!looksLikeVideo(l, r, top, b, rx0, rx1, ry0, ry1)) return Result.NotVideo

        return Result.Region(
            NormRect(l.toFloat() / w, top.toFloat() / h, (r + 1).toFloat() / w, (b + 1).toFloat() / h)
        )
    }

    // Rejects things that move but aren't the video: loading spinners (only their ring changes), small animations
    private fun looksLikeVideo(l: Int, r: Int, top: Int, b: Int, rx0: Int, rx1: Int, ry0: Int, ry1: Int): Boolean {
        val cols = r - l + 1
        val rows = b - top + 1
        val regionW = rx1 - rx0
        val regionH = ry1 - ry0
        val portrait = h > w
        if (portrait) {
            if (cols < regionW * portraitMinWidth) return false
            if (cols.toFloat() / rows < portraitMinAspect) return false
            if (rows < regionH * 0.12f) return false
        } else {
            if (cols < regionW * minSizeFraction || rows < regionH * minSizeFraction) return false
        }
        var moved = 0
        for (y in top..b) for (x in l..r) if (score[y * w + x] > 0.05f) moved++
        return moved >= cols * rows * minFill
    }

    // True if [rect] has been black for roughly the last 10 s: a letterbox/pillarbox bar, not part of the video
    fun isBar(rect: NormRect): Boolean {
        if (w == 0 || h == 0 || samples == 0) return false
        val x0 = (rect.left * w).toInt().coerceIn(0, w)
        val x1 = (rect.right * w).toInt().coerceIn(x0, w)
        val y0 = (rect.top * h).toInt().coerceIn(0, h)
        val y1 = (rect.bottom * h).toInt().coerceIn(y0, h)
        val total = (x1 - x0) * (y1 - y0)
        if (total <= 0) return true // thinner than one cell: nothing to protect
        var bright = 0
        for (y in y0 until y1) for (x in x0 until x1) if (brightMem[y * w + x] > darkLuma) bright++
        return bright <= total * 0.03f
    }

    // Longest run of indices in
    private fun longestRun(values: FloatArray, from: Int, to: Int, threshold: Float): Pair<Int, Int>? {
        var bestStart = -1; var bestEnd = -1
        var start = -1; var lastHit = -1
        for (i in from until to) {
            if (values[i] >= threshold) {
                if (start < 0 || i - lastHit > 3) start = i
                lastHit = i
                if (lastHit - start > bestEnd - bestStart) { bestStart = start; bestEnd = lastHit }
            }
        }
        return if (bestStart < 0) null else bestStart to bestEnd
    }

    private companion object {
        // 0.94 per sample at 4 Hz: a bright pixel (200) takes ~8 s to fall below the dark threshold
        const val BRIGHT_DECAY = 0.94f
    }

    private fun darkCol(x: Int, y0: Int, y1: Int, luma: IntArray): Boolean {
        var bright = 0
        val allowed = ((y1 - y0 + 1) * 0.03f).toInt()
        for (y in y0..y1) if (luma[y * w + x] > darkLuma && ++bright > allowed) return false
        return true
    }

    private fun darkRow(y: Int, x0: Int, x1: Int, luma: IntArray): Boolean {
        var bright = 0
        val allowed = ((x1 - x0 + 1) * 0.03f).toInt()
        val base = y * w
        for (x in x0..x1) if (luma[base + x] > darkLuma && ++bright > allowed) return false
        return true
    }
}

// Turns the detector's estimates into a crop that never jumps around
class VideoCropStabilizer(
    private val ignoreBelow: Float = 0.03f,
    private val firstFitMs: Long = 1_500,
    private val growAfterMs: Long = 2_000,
    private val shrinkAfterMs: Long = 2_000,
) {
    var applied: NormRect? = null
        private set
    private var candidate: NormRect? = null
    private var candidateSinceMs = 0L

    fun feed(rect: NormRect, nowMs: Long, isBar: (NormRect) -> Boolean): NormRect? {
        val current = applied
        if (current != null && current.approxEquals(rect, ignoreBelow)) {
            candidate = null
            return null
        }
        val needMs = when {
            current == null -> firstFitMs
            contains(rect, current) -> growAfterMs
            removedStrips(current, rect).all(isBar) -> shrinkAfterMs
            else -> {
                // Would cut into the picture: never, however long the estimate says so.
                candidate = null
                return null
            }
        }
        val c = candidate
        if (c == null || !c.approxEquals(rect, ignoreBelow)) {
            candidate = rect
            candidateSinceMs = nowMs
            return null
        }
        if (nowMs - candidateSinceMs < needMs) return null
        applied = rect
        candidate = null
        return rect
    }

    fun reset() {
        applied = null
        candidate = null
    }

    private fun contains(outer: NormRect, inner: NormRect): Boolean {
        val s = ignoreBelow / 2
        return inner.left >= outer.left - s && inner.top >= outer.top - s &&
            inner.right <= outer.right + s && inner.bottom <= outer.bottom + s
    }

    companion object {
        // The parts of [old] that are not in [new] (left/right/top/bottom strips)
        fun removedStrips(old: NormRect, new: NormRect): List<NormRect> {
            val out = mutableListOf<NormRect>()
            if (new.left > old.left) out += NormRect(old.left, old.top, minOf(new.left, old.right), old.bottom)
            if (new.right < old.right) out += NormRect(maxOf(new.right, old.left), old.top, old.right, old.bottom)
            if (new.top > old.top) out += NormRect(old.left, old.top, old.right, minOf(new.top, old.bottom))
            if (new.bottom < old.bottom) out += NormRect(old.left, maxOf(new.bottom, old.top), old.right, old.bottom)
            return out
        }
    }
}
