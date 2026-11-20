package com.fitcast.sender.video

import android.media.MediaCodec
import android.media.MediaCodecInfo
import android.media.MediaFormat
import android.os.Build
import android.os.Bundle
import android.view.Surface
import com.fitcast.protocol.VideoConfig
import com.fitcast.sender.compat.EncodeConfig
import com.fitcast.sender.compat.EncoderInfo
import com.fitcast.sender.util.FcLog
import java.nio.ByteBuffer

// H.264 encoder with Surface input
class VideoEncoder(private val sink: Sink) {

    interface Sink {
        // Codec config (SPS/PPS) is known
        fun onVideoFormat(config: VideoConfig, format: MediaFormat)

        // One encoded access unit
        fun onVideoFrame(buffer: ByteBuffer, info: MediaCodec.BufferInfo, keyFrame: Boolean)

        // The codec failed while running (called on the drain thread)
        fun onVideoEncoderError(error: Throwable)
    }

    private var codec: MediaCodec? = null
    private var drainThread: Thread? = null
    @Volatile private var running = false
    lateinit var inputSurface: Surface
        private set
    lateinit var config: EncodeConfig
        private set
    lateinit var encoderName: String
        private set
    var bitrateModeName = "default"
        private set

    @Volatile var framesEncoded = 0L
        private set
    @Volatile var bytesEncoded = 0L
        private set

    // Configures and starts [info] with [cfg]
    fun start(info: EncoderInfo, cfg: EncodeConfig) {
        val attempts = listOf(true, false) // with optional low-latency keys, then minimal
        var lastError: Exception? = null
        for (withExtras in attempts) {
            val c = MediaCodec.createByCodecName(info.name)
            try {
                val format = buildFormat(info, cfg, withExtras)
                c.configure(format, null, null, MediaCodec.CONFIGURE_FLAG_ENCODE)
                inputSurface = c.createInputSurface()
                c.start()
                codec = c
                config = cfg
                encoderName = info.name
                FcLog.i(TAG, "Started ${info.name} $cfg mode=$bitrateModeName extras=$withExtras")
                running = true
                drainThread = Thread({ drainLoop(c) }, "FitCast-VideoDrain").apply { start() }
                return
            } catch (e: Exception) {
                lastError = e
                FcLog.w(TAG, "configure/start failed for ${info.name} $cfg extras=$withExtras", e)
                try { c.release() } catch (ignored: Exception) {}
            }
        }
        throw IllegalStateException("Encoder ${info.name} rejected $cfg", lastError)
    }

    private fun buildFormat(info: EncoderInfo, cfg: EncodeConfig, extras: Boolean): MediaFormat {
        val f = MediaFormat.createVideoFormat(info.mime, cfg.width, cfg.height)
        f.setInteger(MediaFormat.KEY_COLOR_FORMAT, MediaCodecInfo.CodecCapabilities.COLOR_FormatSurface)
        f.setInteger(MediaFormat.KEY_BIT_RATE, info.clampBitrate(cfg.bitrate))
        f.setInteger(MediaFormat.KEY_FRAME_RATE, cfg.fps)
        f.setInteger(MediaFormat.KEY_I_FRAME_INTERVAL, 2)
        // Re-send the last frame after 100 ms of no new frames (static screen).
        f.setLong(MediaFormat.KEY_REPEAT_PREVIOUS_FRAME_AFTER, 100_000L)
        bitrateModeName = "default"
        if (extras) {
            when {
                info.supportsVbr -> {
                    f.setInteger(MediaFormat.KEY_BITRATE_MODE, MediaCodecInfo.EncoderCapabilities.BITRATE_MODE_VBR)
                    bitrateModeName = "VBR"
                }
                info.supportsCbr -> {
                    f.setInteger(MediaFormat.KEY_BITRATE_MODE, MediaCodecInfo.EncoderCapabilities.BITRATE_MODE_CBR)
                    bitrateModeName = "CBR"
                }
            }
            f.setInteger(MediaFormat.KEY_PRIORITY, 0) // 0 = realtime
            f.setInteger(MediaFormat.KEY_MAX_B_FRAMES, 0)
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) f.setInteger(MediaFormat.KEY_LATENCY, 1)
        }
        return f
    }

    private fun drainLoop(c: MediaCodec) {
        val info = MediaCodec.BufferInfo()
        var csdFromBuffer: ByteArray? = null
        var formatSent = false
        try {
            while (running) {
                val index = c.dequeueOutputBuffer(info, 10_000)
                when {
                    index == MediaCodec.INFO_TRY_AGAIN_LATER -> Unit
                    index == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED -> {
                        val fmt = c.outputFormat
                        sendFormat(fmt, csdFromBuffer)
                        formatSent = true
                    }
                    index >= 0 -> {
                        val buf = c.getOutputBuffer(index)
                        if (buf != null && info.size > 0) {
                            buf.position(info.offset)
                            buf.limit(info.offset + info.size)
                            if (info.flags and MediaCodec.BUFFER_FLAG_CODEC_CONFIG != 0) {
                                // SPS/PPS also arrive as a buffer; keep them in case the format lacks csd.
                                csdFromBuffer = ByteArray(info.size).also { buf.get(it) }
                                if (formatSent.not()) sendFormat(c.outputFormat, csdFromBuffer)
                                formatSent = true
                            } else {
                                val key = info.flags and MediaCodec.BUFFER_FLAG_KEY_FRAME != 0
                                framesEncoded++
                                bytesEncoded += info.size
                                FcLog.frame(TAG) { "frame pts=${info.presentationTimeUs} size=${info.size} key=$key" }
                                sink.onVideoFrame(buf, info, key)
                            }
                        }
                        c.releaseOutputBuffer(index, false)
                        if (info.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM != 0) break
                    }
                }
            }
        } catch (t: Throwable) {
            if (running) {
                FcLog.e(TAG, "Encoder failed while running", t)
                sink.onVideoEncoderError(t)
            }
        }
    }

    private fun sendFormat(format: MediaFormat, csdFallback: ByteArray?) {
        val csd0 = format.getByteBuffer("csd-0")?.let { copy(it) } ?: csdFallback ?: ByteArray(0)
        val csd1 = format.getByteBuffer("csd-1")?.let { copy(it) } ?: ByteArray(0)
        val w = if (format.containsKey(MediaFormat.KEY_WIDTH)) format.getInteger(MediaFormat.KEY_WIDTH) else config.width
        val h = if (format.containsKey(MediaFormat.KEY_HEIGHT)) format.getInteger(MediaFormat.KEY_HEIGHT) else config.height
        val vc = VideoConfig(MediaFormat.MIMETYPE_VIDEO_AVC, w, h, config.fps, config.bitrate, csd0, csd1)
        FcLog.i(TAG, "Output format: $vc")
        sink.onVideoFormat(vc, format)
    }

    private fun copy(b: ByteBuffer): ByteArray {
        val d = b.duplicate()
        d.position(0)
        return ByteArray(d.remaining()).also { d.get(it) }
    }

    // Asks for an IDR frame as soon as possible (receiver joined, decoder error, frames dropped)
    fun requestKeyFrame() {
        val c = codec ?: return
        try {
            c.setParameters(Bundle().apply { putInt(MediaCodec.PARAMETER_KEY_REQUEST_SYNC_FRAME, 0) })
        } catch (e: IllegalStateException) {
            FcLog.w(TAG, "requestKeyFrame failed", e)
        }
    }

    // Changes the target bitrate on the fly (adaptive quality)
    fun setBitrate(bps: Int) {
        val c = codec ?: return
        try {
            c.setParameters(Bundle().apply { putInt(MediaCodec.PARAMETER_KEY_VIDEO_BITRATE, bps) })
            FcLog.i(TAG, "Bitrate → ${bps / 1000} kbps")
        } catch (e: IllegalStateException) {
            FcLog.w(TAG, "setBitrate failed", e)
        }
    }

    // Stops and releases everything
    fun release() {
        running = false
        drainThread?.join(1_000)
        drainThread = null
        codec?.let { c ->
            try { c.stop() } catch (ignored: Exception) {}
            try { c.release() } catch (ignored: Exception) {}
        }
        codec = null
        if (::inputSurface.isInitialized) inputSurface.release()
    }

    companion object {
        private const val TAG = "Encoder"
    }
}
