package com.fitcast.receiver.media

import android.media.MediaCodec
import android.media.MediaFormat
import android.os.Build
import android.view.Surface
import com.fitcast.protocol.BufferPool
import com.fitcast.protocol.VideoConfig
import com.fitcast.receiver.util.RxLog
import java.nio.ByteBuffer

// H.264 decoder rendering straight to the SurfaceView's Surface, on one dedicated thread that both feeds input and releases output
class VideoPipeline(
    private val pool: BufferPool,
    private val surface: Surface,
    private val audioClock: () -> Long?,
    private val listener: Listener,
) {
    interface Listener {
        fun onVideoSizeChanged(width: Int, height: Int)
        fun requestKeyFrame()
    }

    val queue = FrameQueue(pool)
    private var thread: Thread? = null
    @Volatile private var running = false
    @Volatile private var pendingConfig: VideoConfig? = null
    private var config: VideoConfig? = null
    private var codec: MediaCodec? = null

    // Output held back by A/V sync.
    private var heldIndex = -1
    private var heldPtsUs = 0L

    // Stats
    @Volatile var framesReceived = 0L
        private set
    @Volatile var framesRendered = 0L
        private set
    @Volatile var framesLate = 0L
        private set
    @Volatile var avgDecodeMs = 0f
        private set
    private val inputTimes = LongArray(64)
    private val inputPts = LongArray(64)
    private var inputSlot = 0

    val framesDropped: Long get() = framesLate + queue.dropped

    fun start() {
        running = true
        thread = Thread({ loop() }, "FitCastRx-Video").apply {
            priority = Thread.MAX_PRIORITY
            start()
        }
    }

    fun configure(cfg: VideoConfig) {
        if (cfg == config && pendingConfig == null) return // duplicate (encoders may report the format twice)
        pendingConfig = cfg
        // Frames for the new config start with a keyframe; drop the old ones now.
        queue.reset()
    }

    // Takes ownership of [data] (a pool array)
    fun push(data: ByteArray, length: Int, ptsUs: Long, keyFrame: Boolean) {
        framesReceived++
        // While A/V sync holds frames, allow a larger backlog before dropping.
        queue.maxSpanUs = if (audioClock() != null) 400_000 else 150_000
        if (queue.push(EncodedFrame(data, length, ptsUs, keyFrame, System.nanoTime()))) listener.requestKeyFrame()
    }

    private fun loop() {
        val info = MediaCodec.BufferInfo()
        while (running) {
            try {
                pendingConfig?.let { cfg ->
                    pendingConfig = null
                    reconfigure(cfg)
                }
                val c = codec
                if (c == null) {
                    queue.poll(10)?.let { queue.recycle(it) }
                    continue
                }
                feed(c)
                drain(c, info)
            } catch (e: Exception) {
                if (!running) break
                // MediaCodec.CodecException / IllegalStateException: rebuild the decoder and resync on a keyframe.
                RxLog.w(TAG, "Decoder error, reconfiguring", e)
                val cfg = config
                releaseCodec()
                config = null
                if (cfg != null) pendingConfig = cfg
                queue.reset()
                listener.requestKeyFrame()
                Thread.sleep(50)
            }
        }
        releaseCodec()
    }

    private fun feed(c: MediaCodec) {
        // Don't wait long for input if an output frame is being held for sync.
        val frame = queue.poll(if (heldIndex >= 0) 0 else 4) ?: return
        val idx = c.dequeueInputBuffer(if (heldIndex >= 0) 0 else 5_000)
        if (idx < 0) {
            // Decoder input is full (usually because output is held for A/V sync): retry later.
            queue.pushFront(frame)
            return
        }
        try {
            val buf = c.getInputBuffer(idx)!!
            buf.clear()
            buf.put(frame.data, 0, frame.length)
            val flags = if (frame.keyFrame) MediaCodec.BUFFER_FLAG_KEY_FRAME else 0
            c.queueInputBuffer(idx, 0, frame.length, frame.ptsUs, flags)
            inputPts[inputSlot] = frame.ptsUs
            inputTimes[inputSlot] = System.nanoTime()
            inputSlot = (inputSlot + 1) % inputPts.size
        } finally {
            queue.recycle(frame)
        }
    }

    private fun drain(c: MediaCodec, info: MediaCodec.BufferInfo) {
        while (true) {
            if (heldIndex >= 0) {
                if (!releaseIfDue(c, heldIndex, heldPtsUs)) return
                heldIndex = -1
            }
            val idx = c.dequeueOutputBuffer(info, if (queue.size > 0) 0 else 2_000)
            when {
                idx == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED -> {
                    val f = c.outputFormat
                    RxLog.i(TAG, "Decoder output format: $f")
                }
                idx < 0 -> return
                else -> {
                    noteDecodeTime(info.presentationTimeUs)
                    if (!releaseIfDue(c, idx, info.presentationTimeUs)) {
                        heldIndex = idx
                        heldPtsUs = info.presentationTimeUs
                        return
                    }
                }
            }
        }
    }

    // Renders or drops the output buffer if it's time; returns false if it must wait
    private fun releaseIfDue(c: MediaCodec, index: Int, ptsUs: Long): Boolean {
        return when (val d = AvSync.decide(ptsUs, audioClock())) {
            AvSync.Decision.Render -> {
                c.releaseOutputBuffer(index, true)
                framesRendered++
                RxLog.frame(TAG) { "render pts=$ptsUs" }
                true
            }
            AvSync.Decision.Drop -> {
                c.releaseOutputBuffer(index, false)
                framesLate++
                true
            }
            is AvSync.Decision.Wait -> {
                // Sleep a little (at most 5 ms) so input keeps flowing while we wait.
                Thread.sleep(minOf(d.us / 1000, 5L).coerceAtLeast(1L))
                false
            }
        }
    }

    private fun noteDecodeTime(ptsUs: Long) {
        for (i in inputPts.indices) {
            if (inputPts[i] == ptsUs && inputTimes[i] != 0L) {
                val ms = (System.nanoTime() - inputTimes[i]) / 1_000_000f
                avgDecodeMs = if (avgDecodeMs == 0f) ms else avgDecodeMs * 0.9f + ms * 0.1f
                inputTimes[i] = 0L
                return
            }
        }
    }

    private fun reconfigure(cfg: VideoConfig) {
        releaseCodec()
        config = cfg
        val format = MediaFormat.createVideoFormat(cfg.mime, cfg.width, cfg.height)
        if (cfg.csd0.isNotEmpty()) format.setByteBuffer("csd-0", ByteBuffer.wrap(cfg.csd0))
        if (cfg.csd1.isNotEmpty()) format.setByteBuffer("csd-1", ByteBuffer.wrap(cfg.csd1))
        format.setInteger(MediaFormat.KEY_MAX_INPUT_SIZE, maxOf(cfg.width * cfg.height, 512 * 1024))
        format.setInteger(MediaFormat.KEY_PRIORITY, 0)
        val lowLatency = DecoderCaps.supportsLowLatency(cfg.mime)
        if (lowLatency && Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            format.setInteger(MediaFormat.KEY_LOW_LATENCY, 1)
        }
        val c = MediaCodec.createDecoderByType(cfg.mime)
        try {
            c.configure(format, surface, null, 0)
        } catch (e: Exception) {
            // Retry with only the essentials (some old TV decoders reject optional keys).
            RxLog.w(TAG, "configure with optional keys failed, retrying minimal", e)
            c.reset()
            val minimal = MediaFormat.createVideoFormat(cfg.mime, cfg.width, cfg.height)
            if (cfg.csd0.isNotEmpty()) minimal.setByteBuffer("csd-0", ByteBuffer.wrap(cfg.csd0))
            if (cfg.csd1.isNotEmpty()) minimal.setByteBuffer("csd-1", ByteBuffer.wrap(cfg.csd1))
            c.configure(minimal, surface, null, 0)
        }
        c.start()
        codec = c
        RxLog.i(TAG, "Decoder ${c.name} ready: $cfg lowLatency=$lowLatency")
        listener.onVideoSizeChanged(cfg.width, cfg.height)
        listener.requestKeyFrame()
    }

    private fun releaseCodec() {
        heldIndex = -1
        codec?.let { c ->
            try { c.stop() } catch (ignored: Exception) {}
            try { c.release() } catch (ignored: Exception) {}
        }
        codec = null
    }

    fun release() {
        running = false
        queue.reset()
        thread?.join(1_000)
        thread = null
    }

    companion object {
        private const val TAG = "Video"
    }
}
