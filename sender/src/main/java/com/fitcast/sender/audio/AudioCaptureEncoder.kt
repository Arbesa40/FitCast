package com.fitcast.sender.audio

import android.annotation.SuppressLint
import android.media.AudioAttributes
import android.media.AudioFormat
import android.media.AudioPlaybackCaptureConfiguration
import android.media.AudioRecord
import android.media.AudioTimestamp
import android.media.MediaCodec
import android.media.MediaCodecInfo
import android.media.MediaFormat
import android.media.projection.MediaProjection
import com.fitcast.protocol.AudioConfig
import com.fitcast.protocol.MonotonicClock
import com.fitcast.sender.util.FcLog
import java.nio.ByteBuffer

// Captures what other apps are playing (AudioPlaybackCapture, Android 10+) and encodes it to AAC-LC
class AudioCaptureEncoder(private val sink: Sink) {

    interface Sink {
        fun onAudioConfig(config: AudioConfig)
        fun onAudioFrame(buffer: ByteBuffer, info: MediaCodec.BufferInfo)
        fun onAudioError(error: Throwable)
    }

    private var record: AudioRecord? = null
    private var codec: MediaCodec? = null
    private var thread: Thread? = null
    @Volatile private var running = false
    var sampleRate = 0
        private set

    // Last time (uptime ms) the captured audio was not silent; 0 if never
    @Volatile var lastSoundMs = 0L
        private set
    private val channels = 2

    // Throws if capture can't start (no permission, unsupported)
    @SuppressLint("MissingPermission") // RECORD_AUDIO is checked by the caller before starting
    fun start(projection: MediaProjection) {
        val captureConfig = AudioPlaybackCaptureConfiguration.Builder(projection)
            .addMatchingUsage(AudioAttributes.USAGE_MEDIA)
            .addMatchingUsage(AudioAttributes.USAGE_GAME)
            .addMatchingUsage(AudioAttributes.USAGE_UNKNOWN)
            .build()

        var lastError: Exception? = null
        for (rate in intArrayOf(48_000, 44_100)) {
            try {
                val minBuf = AudioRecord.getMinBufferSize(rate, AudioFormat.CHANNEL_IN_STEREO, AudioFormat.ENCODING_PCM_16BIT)
                if (minBuf <= 0) continue
                val r = AudioRecord.Builder()
                    .setAudioFormat(
                        AudioFormat.Builder()
                            .setEncoding(AudioFormat.ENCODING_PCM_16BIT)
                            .setSampleRate(rate)
                            .setChannelMask(AudioFormat.CHANNEL_IN_STEREO)
                            .build()
                    )
                    .setBufferSizeInBytes(maxOf(minBuf * 2, rate / 10 * channels * 2)) // ≥100 ms
                    .setAudioPlaybackCaptureConfig(captureConfig)
                    .build()
                if (r.state != AudioRecord.STATE_INITIALIZED) {
                    r.release(); continue
                }
                val c = createEncoder(rate)
                record = r
                codec = c
                sampleRate = rate
                break
            } catch (e: Exception) {
                lastError = e
                FcLog.w(TAG, "Audio capture at $rate Hz failed", e)
            }
        }
        val r = record ?: throw IllegalStateException("Audio playback capture unavailable", lastError)
        val c = codec!!
        r.startRecording()
        running = true
        thread = Thread({ loop(r, c) }, "FitCast-Audio").apply { start() }
        FcLog.i(TAG, "Audio capture started: $sampleRate Hz stereo → AAC-LC $BITRATE bps")
    }

    private fun createEncoder(rate: Int): MediaCodec {
        val f = MediaFormat.createAudioFormat(MediaFormat.MIMETYPE_AUDIO_AAC, rate, channels)
        f.setInteger(MediaFormat.KEY_AAC_PROFILE, MediaCodecInfo.CodecProfileLevel.AACObjectLC)
        f.setInteger(MediaFormat.KEY_BIT_RATE, BITRATE)
        f.setInteger(MediaFormat.KEY_MAX_INPUT_SIZE, 16_384)
        val c = MediaCodec.createEncoderByType(MediaFormat.MIMETYPE_AUDIO_AAC)
        try {
            c.configure(f, null, null, MediaCodec.CONFIGURE_FLAG_ENCODE)
            c.start()
        } catch (e: Exception) {
            c.release()
            throw e
        }
        return c
    }

    // One thread both feeds PCM in and drains AAC out (synchronous MediaCodec mode)
    private fun loop(r: AudioRecord, c: MediaCodec) {
        val pcm = ByteArray(4096)
        val ts = AudioTimestamp()
        val info = MediaCodec.BufferInfo()
        val bytesPerFrame = channels * 2
        var framesRead = 0L
        try {
            while (running) {
                val n = r.read(pcm, 0, pcm.size)
                if (n <= 0) {
                    if (n < 0) throw IllegalStateException("AudioRecord.read returned $n")
                    continue
                }
                // Capture time of the first sample in this chunk.
                val ptsUs = if (r.getTimestamp(ts, AudioTimestamp.TIMEBASE_MONOTONIC) == AudioRecord.SUCCESS) {
                    val framesSinceStamp = framesRead - ts.framePosition
                    ts.nanoTime / 1000 + framesSinceStamp * 1_000_000L / sampleRate
                } else {
                    MonotonicClock.nowUs() - (n / bytesPerFrame) * 1_000_000L / sampleRate
                }
                framesRead += n / bytesPerFrame
                if (!isSilent(pcm, n)) lastSoundMs = android.os.SystemClock.uptimeMillis()

                var offset = 0
                while (offset < n && running) {
                    val inIndex = c.dequeueInputBuffer(10_000)
                    if (inIndex < 0) continue
                    val inBuf = c.getInputBuffer(inIndex) ?: continue
                    inBuf.clear()
                    val chunk = minOf(inBuf.remaining(), n - offset)
                    inBuf.put(pcm, offset, chunk)
                    val chunkPts = ptsUs + (offset / bytesPerFrame) * 1_000_000L / sampleRate
                    c.queueInputBuffer(inIndex, 0, chunk, chunkPts, 0)
                    offset += chunk
                }
                drain(c, info)
            }
        } catch (t: Throwable) {
            if (running) {
                FcLog.e(TAG, "Audio capture failed", t)
                sink.onAudioError(t)
            }
        }
    }

    // True if every 16-bit sample in the chunk is (nearly) zero
    private fun isSilent(pcm: ByteArray, n: Int): Boolean {
        var i = 0
        while (i + 1 < n) {
            val sample = (pcm[i].toInt() and 0xFF) or (pcm[i + 1].toInt() shl 8)
            if (sample > 8 || sample < -8) return false
            i += 2
        }
        return true
    }

    private fun drain(c: MediaCodec, info: MediaCodec.BufferInfo) {
        while (true) {
            val index = c.dequeueOutputBuffer(info, 0)
            when {
                index == MediaCodec.INFO_TRY_AGAIN_LATER -> return
                index == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED -> {
                    val fmt = c.outputFormat
                    val csd = fmt.getByteBuffer("csd-0")?.let { b ->
                        val d = b.duplicate(); d.position(0); ByteArray(d.remaining()).also { d.get(it) }
                    } ?: ByteArray(0)
                    sink.onAudioConfig(AudioConfig(MediaFormat.MIMETYPE_AUDIO_AAC, sampleRate, channels, BITRATE, csd))
                }
                index >= 0 -> {
                    val buf = c.getOutputBuffer(index)
                    val isConfig = info.flags and MediaCodec.BUFFER_FLAG_CODEC_CONFIG != 0
                    if (buf != null && info.size > 0 && !isConfig) {
                        buf.position(info.offset)
                        buf.limit(info.offset + info.size)
                        sink.onAudioFrame(buf, info)
                    }
                    c.releaseOutputBuffer(index, false)
                }
            }
        }
    }

    fun release() {
        running = false
        try { record?.stop() } catch (ignored: Exception) {}
        thread?.join(1_000)
        thread = null
        try { record?.release() } catch (ignored: Exception) {}
        record = null
        codec?.let { c ->
            try { c.stop() } catch (ignored: Exception) {}
            try { c.release() } catch (ignored: Exception) {}
        }
        codec = null
    }

    companion object {
        private const val TAG = "Audio"
        const val BITRATE = 128_000
    }
}
