package com.fitcast.receiver.media

import android.media.MediaCodecInfo
import android.media.MediaCodecList
import android.media.MediaFormat
import android.os.Build
import com.fitcast.protocol.VideoLimits

// What this TV can decode, probed at runtime with MediaCodecList (never assumed)
object DecoderCaps {
    private val candidates = listOf(
        Triple(3840, 2160, 60), Triple(3840, 2160, 30),
        Triple(1920, 1080, 60), Triple(1920, 1080, 30),
        Triple(1280, 720, 60), Triple(1280, 720, 30),
        Triple(960, 540, 30),
    )

    fun maxVideo(mime: String = MediaFormat.MIMETYPE_VIDEO_AVC): VideoLimits {
        val decoders = decodersFor(mime)
        for ((w, h, fps) in candidates) {
            val ok = decoders.any { info ->
                val vc = info.getCapabilitiesForType(mime).videoCapabilities ?: return@any false
                try { vc.areSizeAndRateSupported(w, h, fps.toDouble()) } catch (e: IllegalArgumentException) { false }
            }
            if (ok) return VideoLimits(w, h, fps)
        }
        return VideoLimits(1280, 720, 30) // conservative default if the tables are empty/broken
    }

    fun decodableVideoMimes(): List<String> =
        listOf(MediaFormat.MIMETYPE_VIDEO_AVC, MediaFormat.MIMETYPE_VIDEO_HEVC).filter { decodersFor(it).isNotEmpty() }

    fun decodableAudioMimes(): List<String> =
        listOf(MediaFormat.MIMETYPE_AUDIO_AAC).filter { decodersFor(it).isNotEmpty() }

    // True if the default decoder for [mime] advertises the low-latency feature (API 30+)
    fun supportsLowLatency(mime: String): Boolean {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.R) return false
        return decodersFor(mime).any { info ->
            info.getCapabilitiesForType(mime).isFeatureSupported(MediaCodecInfo.CodecCapabilities.FEATURE_LowLatency)
        }
    }

    fun describe(): String = buildString {
        for (mime in listOf(MediaFormat.MIMETYPE_VIDEO_AVC, MediaFormat.MIMETYPE_VIDEO_HEVC, MediaFormat.MIMETYPE_AUDIO_AAC)) {
            val names = decodersFor(mime).joinToString { it.name }
            append(mime).append(": ").append(names.ifEmpty { "none" }).append('\n')
        }
        append("Max AVC decode: ").append(maxVideo())
    }

    private fun decodersFor(mime: String): List<MediaCodecInfo> =
        MediaCodecList(MediaCodecList.REGULAR_CODECS).codecInfos.filter { info ->
            !info.isEncoder && info.supportedTypes.any { it.equals(mime, ignoreCase = true) }
        }
}
