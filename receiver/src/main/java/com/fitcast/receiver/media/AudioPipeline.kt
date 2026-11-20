package com.fitcast.receiver.media

import android.media.AudioAttributes
import android.media.AudioFormat
import android.media.AudioManager
import android.media.AudioTrack
import android.media.MediaCodec
import android.media.MediaFormat
import android.os.Build
import android.os.SystemClock
import com.fitcast.protocol.AudioConfig
import com.fitcast.protocol.BufferPool
import com.fitcast.receiver.util.RxLog
import java.nio.ByteBuffer

// AAC decoder → AudioTrack, on its own thread
class AudioPipeline(private val pool: BufferPool) {
    private val queue = FrameQueue(pool, maxSpanUs = 250_000, maxFrames = 40)
    private var thread: Thread? = null
    @Volatile private var running = false
    @Volatile private var pendingConfig: AudioConfig? = null
    private var config: AudioConfig? = null
    private var codec: MediaCodec? = null
    private var track: AudioTrack? = null

    // Clock bookkeeping (written on the audio thread, read by the video thread).
    @Volatile private var sampleRate = 48_000
    @Volatile private var framesWritten = 0L
    @Volatile private var lastEndPtsUs = 0L
    @Volatile private var lastWriteMs = 0L

    @Volatile var active = false
        private set

    fun start() {
        running = true
        thread = Thread({ loop() }, "FitCastRx-Audio").apply { start() }
    }

    fun configure(cfg: AudioConfig) {
        pendingConfig = cfg
    }

    // Takes ownership of [data] (a pool array)
    fun push(data: ByteArray, length: Int, ptsUs: Long) {
        // Every AAC frame is independently decodable, so mark each as a "key" frame for the queue.
        queue.push(EncodedFrame(data, length, ptsUs, keyFrame = true, arrivalNs = System.nanoTime()))
    }

    // PTS (sender clock, µs) of the audio currently audible, or null if audio isn't playing
    fun clockUs(): Long? {
        val t = track ?: return null
        if (!active || SystemClock.uptimeMillis() - lastWriteMs > 300) return null
        val head = t.playbackHeadPosition.toLong() and 0xFFFF_FFFFL
        val pending = (framesWritten - head).coerceAtLeast(0)
        return lastEndPtsUs - pending * 1_000_000L / sampleRate
    }

    private fun loop() {
        val info = MediaCodec.BufferInfo()
        var pcm = ByteArray(8192)
        try {
            while (running) {
                pendingConfig?.let { cfg ->
                    pendingConfig = null
                    if (cfg != config) reconfigure(cfg)
                }
                val c = codec
                if (c == null) {
                    queue.poll(10)?.let { queue.recycle(it) }
                    continue
                }
                // Feed one frame.
                val frame = queue.poll(5)
                if (frame != null) {
                    try {
                        val idx = c.dequeueInputBuffer(10_000)
                        if (idx >= 0) {
                            val buf = c.getInputBuffer(idx)!!
                            buf.clear()
                            buf.put(frame.data, 0, frame.length)
                            c.queueInputBuffer(idx, 0, frame.length, frame.ptsUs, 0)
                        }
                    } finally {
                        queue.recycle(frame)
                    }
                }
                // Drain all ready PCM into the AudioTrack.
                while (true) {
                    val out = c.dequeueOutputBuffer(info, 0)
                    if (out == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED) {
                        createTrack(c.outputFormat)
                        continue
                    }
                    if (out < 0) break
                    val buf = c.getOutputBuffer(out)
                    if (buf != null && info.size > 0) {
                        if (pcm.size < info.size) pcm = ByteArray(info.size)
                        buf.position(info.offset)
                        buf.get(pcm, 0, info.size)
                        writePcm(pcm, info.size, info.presentationTimeUs)
                    }
                    c.releaseOutputBuffer(out, false)
                }
            }
        } catch (t: Throwable) {
            if (running) RxLog.e(TAG, "Audio pipeline failed; continuing without audio", t)
        } finally {
            active = false
            releaseCodec()
        }
    }

    private fun reconfigure(cfg: AudioConfig) {
        releaseCodec()
        config = cfg
        try {
            val f = MediaFormat.createAudioFormat(cfg.mime, cfg.sampleRate, cfg.channelCount)
            if (cfg.csd0.isNotEmpty()) f.setByteBuffer("csd-0", ByteBuffer.wrap(cfg.csd0))
            val c = MediaCodec.createDecoderByType(cfg.mime)
            c.configure(f, null, null, 0)
            c.start()
            codec = c
            sampleRate = cfg.sampleRate
            createTrack(null)
            RxLog.i(TAG, "Audio decoder ready: $cfg")
        } catch (e: Exception) {
            RxLog.e(TAG, "Audio decoder setup failed: $cfg", e)
            releaseCodec()
        }
    }

    private fun createTrack(format: MediaFormat?) {
        val rate = format?.takeIf { it.containsKey(MediaFormat.KEY_SAMPLE_RATE) }?.getInteger(MediaFormat.KEY_SAMPLE_RATE)
            ?: config?.sampleRate ?: 48_000
        val channels = format?.takeIf { it.containsKey(MediaFormat.KEY_CHANNEL_COUNT) }?.getInteger(MediaFormat.KEY_CHANNEL_COUNT)
            ?: config?.channelCount ?: 2
        val existing = track
        if (existing != null && existing.sampleRate == rate && existing.channelCount == channels) return
        existing?.let { try { it.stop() } catch (ignored: Exception) {}; it.release() }

        val mask = if (channels == 1) AudioFormat.CHANNEL_OUT_MONO else AudioFormat.CHANNEL_OUT_STEREO
        val minBuf = AudioTrack.getMinBufferSize(rate, mask, AudioFormat.ENCODING_PCM_16BIT)
        val builder = AudioTrack.Builder()
            .setAudioAttributes(
                AudioAttributes.Builder()
                    .setUsage(AudioAttributes.USAGE_MEDIA)
                    .setContentType(AudioAttributes.CONTENT_TYPE_MOVIE)
                    .build()
            )
            .setAudioFormat(
                AudioFormat.Builder()
                    .setEncoding(AudioFormat.ENCODING_PCM_16BIT)
                    .setSampleRate(rate)
                    .setChannelMask(mask)
                    .build()
            )
            .setBufferSizeInBytes(maxOf(minBuf * 2, rate / 20 * channels * 2)) // ≥50 ms
            .setTransferMode(AudioTrack.MODE_STREAM)
            .setSessionId(AudioManager.AUDIO_SESSION_ID_GENERATE)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            builder.setPerformanceMode(AudioTrack.PERFORMANCE_MODE_LOW_LATENCY)
        }
        val t = builder.build()
        t.play()
        track = t
        sampleRate = rate
        framesWritten = 0
        bytesPerFrame = channels * 2
        RxLog.i(TAG, "AudioTrack $rate Hz, $channels ch, buffer ${t.bufferSizeInFrames} frames")
    }

    private var bytesPerFrame = 4

    private fun writePcm(pcm: ByteArray, size: Int, ptsUs: Long) {
        val t = track ?: return
        var off = 0
        while (off < size && running) {
            val n = t.write(pcm, off, size - off) // blocking: paces this thread to real time
            if (n <= 0) break
            off += n
        }
        val frames = size / bytesPerFrame
        framesWritten += frames
        lastEndPtsUs = ptsUs + frames * 1_000_000L / sampleRate
        lastWriteMs = SystemClock.uptimeMillis()
        active = true
    }

    private fun releaseCodec() {
        codec?.let { c ->
            try { c.stop() } catch (ignored: Exception) {}
            try { c.release() } catch (ignored: Exception) {}
        }
        codec = null
        track?.let { t ->
            try { t.pause(); t.flush(); t.stop() } catch (ignored: Exception) {}
            t.release()
        }
        track = null
        active = false
    }

    fun release() {
        running = false
        queue.reset()
        thread?.join(1_000)
        thread = null
    }

    companion object {
        private const val TAG = "Audio"
    }
}
