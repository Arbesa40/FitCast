package com.fitcast.sender.video

class CropAnimator(private val durationMs: Long = 350L) {
    private var from = NormRect.FULL
    private var to = NormRect.FULL
    private var startMs = 0L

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
