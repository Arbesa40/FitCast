package com.fitcast.sender.compat

import com.fitcast.sender.video.CropMath
import kotlin.math.roundToInt

// One rung of the encode-quality fallback ladder
data class QualityLevel(val height: Int, val fps: Int) {
    override fun toString() = "${height}p$fps"
}

// A concrete encoder configuration to try
data class EncodeConfig(
    val width: Int,
    val height: Int,
    val fps: Int,
    val bitrate: Int,
    val level: QualityLevel,
) {
    override fun toString() = "${width}x$height@$fps ${"%.1f".format(bitrate / 1e6)}Mbps"
}

// Pure logic for choosing encode sizes (spec: 1080p60 → 1080p30 → 720p60 → 720p30 → 540p30)
object QualityLadder {
    val LEVELS = listOf(
        QualityLevel(1080, 60), QualityLevel(1080, 30),
        QualityLevel(720, 60), QualityLevel(720, 30),
        QualityLevel(540, 30),
    )

    // Default bitrate for a level: ~8 Mbps at 1080p60, scaled by pixel count and frame rate
    fun defaultBitrate(width: Int, height: Int, fps: Int, userMbps: Float = 0f): Int {
        if (userMbps > 0f) return (userMbps * 1_000_000).roundToInt()
        val pixelsRatio = (width.toDouble() * height) / (1920.0 * 1080.0)
        val fpsFactor = if (fps >= 50) 1.0 else 0.7
        return (8_000_000 * pixelsRatio * fpsFactor).roundToInt().coerceIn(1_500_000, 12_000_000)
    }

    // Output size for [height] at [aspect] (width / height), both aligned to [alignment]
    fun outputSize(height: Int, aspect: Float, alignment: Int): Pair<Int, Int> {
        val safeAspect = if (aspect > 0f) aspect else 16f / 9f
        return if (safeAspect >= 1f) {
            val h = CropMath.alignDown(height, alignment)
            val w = CropMath.alignDown((height * safeAspect).roundToInt(), alignment)
            w to h
        } else {
            val w = CropMath.alignDown(height, alignment)
            val h = CropMath.alignDown((height / safeAspect).roundToInt(), alignment)
            w to h
        }
    }

    // Candidate levels from best to worst, filtered by the receiver's limits and the user caps
    fun candidates(
        receiverMaxWidth: Int,
        receiverMaxHeight: Int,
        receiverMaxFps: Int,
        userMaxHeight: Int = 0,
        userMaxFps: Int = 0,
        startAt: QualityLevel? = null,
    ): List<QualityLevel> {
        val maxShort = minOf(receiverMaxWidth, receiverMaxHeight).takeIf { it > 0 } ?: 1080
        val list = LEVELS.filter { lvl ->
            lvl.height <= maxShort &&
                (receiverMaxFps <= 0 || lvl.fps <= receiverMaxFps) &&
                (userMaxHeight <= 0 || lvl.height <= userMaxHeight) &&
                (userMaxFps <= 0 || lvl.fps <= userMaxFps)
        }.ifEmpty { listOf(LEVELS.last()) }
        if (startAt == null) return list
        val idx = list.indexOf(startAt)
        return if (idx > 0) list.subList(idx, list.size) else list
    }

    // The next lower rung after [current] within [candidates], or null if already at the bottom
    fun lower(current: QualityLevel, candidates: List<QualityLevel>): QualityLevel? {
        val i = candidates.indexOf(current)
        return if (i >= 0 && i + 1 < candidates.size) candidates[i + 1] else null
    }

    fun higher(current: QualityLevel, candidates: List<QualityLevel>): QualityLevel? {
        val i = candidates.indexOf(current)
        return if (i > 0) candidates[i - 1] else null
    }
}
