package com.fitcast.sender.compat

import android.media.MediaCodecInfo
import android.media.MediaCodecInfo.CodecCapabilities
import android.media.MediaCodecInfo.EncoderCapabilities
import android.media.MediaCodecList
import android.media.MediaFormat
import android.os.Build

data class EncoderInfo(
    val name: String,
    val mime: String,
    val hardware: Boolean,
    val widthRange: IntRange,
    val heightRange: IntRange,
    val widthAlignment: Int,
    val heightAlignment: Int,
    val bitrateRange: IntRange,
    val supportsVbr: Boolean,
    val supportsCbr: Boolean,
    val maxFps1080: Int,
    val maxFps720: Int,
    internal val caps: CodecCapabilities,
) {
    fun supports(w: Int, h: Int, fps: Int): Boolean {
        val vc = caps.videoCapabilities ?: return false
        return try {
            vc.areSizeAndRateSupported(w, h, fps.toDouble())
        } catch (e: IllegalArgumentException) {
            false
        }
    }

    // Align sizes to at least 8 pixels or more if the encoder requires it
    val alignment: Int get() = maxOf(8, widthAlignment, heightAlignment)

    fun clampBitrate(bps: Int): Int = bps.coerceIn(bitrateRange.first, bitrateRange.last)

    fun describe(): String = buildString {
        append(name).append(if (hardware) " [HW]" else " [SW]")
        append(" sizes ${widthRange.first}-${widthRange.last} x ${heightRange.first}-${heightRange.last}")
        append(", align ${widthAlignment}x$heightAlignment")
        append(", bitrate ${bitrateRange.first / 1000}-${bitrateRange.last / 1000} kbps")
        append(", modes:").append(if (supportsVbr) " VBR" else "").append(if (supportsCbr) " CBR" else "")
        append(", max fps 1080p=$maxFps1080 720p=$maxFps720")
    }
}

object EncoderProbe {
    const val MIME_AVC = MediaFormat.MIMETYPE_VIDEO_AVC

    @Volatile
    private var cached: List<EncoderInfo>? = null

    fun encoders(mime: String = MIME_AVC): List<EncoderInfo> {
        cached?.let { if (mime == MIME_AVC) return it }
        val list = MediaCodecList(MediaCodecList.REGULAR_CODECS).codecInfos
            .filter { it.isEncoder && it.supportedTypes.any { t -> t.equals(mime, ignoreCase = true) } }
            .filterNot { Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q && it.isAlias }
            .mapNotNull { info -> toEncoderInfo(info, mime) }
            .sortedWith(
                compareByDescending<EncoderInfo> { it.hardware }
                    .thenByDescending { it.maxFps1080 }
                    .thenByDescending { it.maxFps720 }
            )
        if (mime == MIME_AVC) cached = list
        return list
    }

    private fun toEncoderInfo(info: MediaCodecInfo, mime: String): EncoderInfo? {
        val caps = try {
            info.getCapabilitiesForType(mime)
        } catch (e: IllegalArgumentException) {
            return null
        }
        val vc = caps.videoCapabilities ?: return null
        val ec: EncoderCapabilities? = caps.encoderCapabilities
        val hardware = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            info.isHardwareAccelerated && !info.isSoftwareOnly
        } else {
            !(info.name.startsWith("OMX.google.") || info.name.startsWith("c2.android."))
        }
        fun maxFps(w: Int, h: Int): Int = listOf(60, 50, 30, 25, 24).firstOrNull { fps ->
            try { vc.areSizeAndRateSupported(w, h, fps.toDouble()) } catch (e: IllegalArgumentException) { false }
        } ?: 0
        return EncoderInfo(
            name = info.name,
            mime = mime,
            hardware = hardware,
            widthRange = vc.supportedWidths.lower..vc.supportedWidths.upper,
            heightRange = vc.supportedHeights.lower..vc.supportedHeights.upper,
            widthAlignment = vc.widthAlignment,
            heightAlignment = vc.heightAlignment,
            bitrateRange = vc.bitrateRange.lower..vc.bitrateRange.upper,
            supportsVbr = ec?.isBitrateModeSupported(EncoderCapabilities.BITRATE_MODE_VBR) == true,
            supportsCbr = ec?.isBitrateModeSupported(EncoderCapabilities.BITRATE_MODE_CBR) == true,
            maxFps1080 = maxOf(maxFps(1920, 1080), maxFps(1920, 1088)),
            maxFps720 = maxFps(1280, 720),
            caps = caps,
        )
    }

    fun maxCapability(): Triple<Int, Int, Int> {
        val best = encoders().firstOrNull() ?: return Triple(1280, 720, 30)
        return when {
            best.maxFps1080 > 0 -> Triple(1920, 1080, best.maxFps1080)
            best.maxFps720 > 0 -> Triple(1280, 720, best.maxFps720)
            else -> Triple(960, 540, 30)
        }
    }

    fun encodableVideoMimes(): List<String> = listOf(MediaFormat.MIMETYPE_VIDEO_AVC, MediaFormat.MIMETYPE_VIDEO_HEVC)
        .filter { m ->
            MediaCodecList(MediaCodecList.REGULAR_CODECS).codecInfos.any { it.isEncoder && m in it.supportedTypes }
        }
}
