package com.fitcast.receiver.net

import android.view.Surface
import com.fitcast.protocol.AudioConfig
import com.fitcast.protocol.BufferPool
import com.fitcast.protocol.Bye
import com.fitcast.protocol.Handshake
import com.fitcast.protocol.Hello
import com.fitcast.protocol.HelloAck
import com.fitcast.protocol.Message
import com.fitcast.protocol.MonotonicClock
import com.fitcast.protocol.Notice
import com.fitcast.protocol.Packet
import com.fitcast.protocol.PacketReader
import com.fitcast.protocol.PacketType
import com.fitcast.protocol.PacketWriter
import com.fitcast.protocol.Ping
import com.fitcast.protocol.Pong
import com.fitcast.protocol.ProtocolVersionMismatchException
import com.fitcast.protocol.RequestKeyframe
import com.fitcast.protocol.Stats
import com.fitcast.protocol.VideoConfig
import com.fitcast.receiver.ReceiverIdentity
import com.fitcast.receiver.media.AudioPipeline
import com.fitcast.receiver.media.VideoPipeline
import com.fitcast.receiver.util.RxLog
import java.io.BufferedInputStream
import java.io.BufferedOutputStream
import java.io.IOException
import java.net.Socket
import java.util.concurrent.atomic.AtomicBoolean

// Live numbers for the TV overlay
data class ReceiverStats(
    val width: Int = 0,
    val height: Int = 0,
    val renderFps: Float = 0f,
    val bitrateKbps: Int = 0,
    val rttMs: Long = 0,
    val latencyEstimateMs: Long = 0,
    val dropped: Long = 0,
    val avgDecodeMs: Float = 0f,
    val audio: Boolean = false,
)

// One phone connected to this TV: handshake (version, pairing)
class ReceiverSession(
    private val socket: Socket,
    private val identity: ReceiverIdentity,
    private val receiverHello: () -> Hello,
    private val surfaceProvider: () -> Surface?,
    private val listener: Listener,
) {
    interface Listener {
        fun onStreaming(senderName: String)
        fun onVideoSize(width: Int, height: Int)
        fun onNotice(notice: Notice)
        fun onStats(stats: ReceiverStats)
        fun onPaired()
        // Always called exactly once at the end, with a user-readable reason (or null)
        fun onEnded(reason: String?)
    }

    private val pool = BufferPool(maxPooled = 48)
    private val ended = AtomicBoolean(false)
    private lateinit var writer: PacketWriter
    private var video: VideoPipeline? = null
    private var audio: AudioPipeline? = null
    @Volatile private var lastHeardMs = 0L
    @Volatile private var rttMs = 0L
    private var timer: Thread? = null
    private var videoConfig: VideoConfig? = null
    @Volatile private var bytesIn = 0L

    // Runs the whole session on the calling thread (the server's per-connection thread)
    fun run() {
        var reason: String? = null
        try {
            socket.tcpNoDelay = true
            socket.soTimeout = 8_000
            val reader = PacketReader(BufferedInputStream(socket.getInputStream(), 64 * 1024))
            writer = PacketWriter(BufferedOutputStream(socket.getOutputStream(), 16 * 1024))

            val hello = try {
                Handshake.readSenderHello(reader, writer)
            } catch (e: ProtocolVersionMismatchException) {
                reason = "A phone with a different FitCast version tried to connect. Update both apps."
                return
            }
            if (!authorize(hello)) {
                reason = null
                return
            }

            socket.soTimeout = 0
            lastHeardMs = nowMs()
            listener.onStreaming(hello.deviceName)
            RxLog.i(TAG, "Streaming from ${hello.deviceName} (${hello.deviceModel}), display ${hello.display}")
            startTimer()
            readLoop(reader)
        } catch (e: IOException) {
            if (!ended.get()) {
                RxLog.w(TAG, "Connection ended: ${e.message}")
                reason = "The phone disconnected."
            }
        } catch (e: Exception) {
            RxLog.e(TAG, "Session error", e)
            reason = "Streaming error: ${e.message}"
        } finally {
            finish(reason)
        }
    }

    // Pairing check, then our HELLO + HELLO_ACK
    private fun authorize(hello: Hello): Boolean {
        val tokenOk = identity.isTrustedToken(hello.pairingToken)
        val codeOk = hello.pairingCode.isNotEmpty() &&
            com.fitcast.protocol.Pairing.secretsMatch(identity.pairingCode, hello.pairingCode)
        if (!tokenOk && !codeOk) {
            val status = if (hello.pairingCode.isEmpty()) HelloAck.Status.PAIRING_REQUIRED else HelloAck.Status.BAD_PAIRING_CODE
            RxLog.i(TAG, "Rejected ${hello.deviceName}: $status")
            writer.write(HelloAck(status, message = if (status == HelloAck.Status.BAD_PAIRING_CODE) "Wrong pairing code" else "Pairing code required"))
            return false
        }
        val token = if (tokenOk) "" else identity.issueToken()
        writer.write(receiverHello())
        writer.write(HelloAck(HelloAck.Status.OK, pairingToken = token))
        if (codeOk) listener.onPaired()
        return true
    }

    private fun readLoop(reader: PacketReader) {
        val packet = Packet()
        while (!ended.get()) {
            if (!reader.read(packet)) throw IOException("Phone closed the connection")
            lastHeardMs = nowMs()
            bytesIn += packet.length + 14
            when (packet.type) {
                PacketType.VIDEO_FRAME -> {
                    val v = video ?: continue
                    val data = pool.acquire(packet.length)
                    System.arraycopy(packet.payload, 0, data, 0, packet.length)
                    v.push(data, packet.length, packet.ptsUs, packet.isKeyFrame)
                }
                PacketType.AUDIO_FRAME -> {
                    val a = audio ?: continue
                    val data = pool.acquire(packet.length)
                    System.arraycopy(packet.payload, 0, data, 0, packet.length)
                    a.push(data, packet.length, packet.ptsUs)
                }
                else -> handleControl(Message.decode(packet))
            }
        }
    }

    private fun handleControl(msg: Message?) {
        when (msg) {
            is VideoConfig -> {
                videoConfig = msg
                val v = video ?: createVideo() ?: return
                v.configure(msg)
            }
            is AudioConfig -> {
                val a = audio ?: AudioPipeline(pool).also { it.start(); audio = it }
                a.configure(msg)
            }
            is Ping -> writer.write(Pong(msg.id, msg.sentAtUs, MonotonicClock.nowUs()))
            is Pong -> rttMs = (MonotonicClock.nowUs() - msg.pingSentAtUs) / 1000
            is Notice -> listener.onNotice(msg)
            is Bye -> {
                RxLog.i(TAG, "Phone said BYE: ${msg.reason} ${msg.message}")
                finish(
                    when (msg.reason) {
                        Bye.Reason.USER_STOPPED -> "Mirroring stopped on the phone."
                        Bye.Reason.CAPTURE_ENDED -> "Screen sharing ended on the phone."
                        else -> msg.message.ifEmpty { "The phone ended the session." }
                    }
                )
            }
            else -> Unit
        }
    }

    private fun createVideo(): VideoPipeline? {
        val surface = waitForSurface() ?: run {
            finish("The TV screen surface isn't available.")
            return null
        }
        val v = VideoPipeline(pool, surface, { audio?.clockUs() }, object : VideoPipeline.Listener {
            override fun onVideoSizeChanged(width: Int, height: Int) = listener.onVideoSize(width, height)
            override fun requestKeyFrame() = send(RequestKeyframe)
        })
        v.start()
        video = v
        return v
    }

    private fun waitForSurface(): Surface? {
        repeat(40) {
            surfaceProvider()?.takeIf { it.isValid }?.let { return it }
            Thread.sleep(50)
        }
        return null
    }

    private fun send(msg: Message) {
        try {
            writer.write(msg)
        } catch (e: IOException) {
            // The read loop will notice the broken socket and end the session.
        }
    }

    private fun startTimer() {
        timer = Thread({
            var id = 0
            var lastBytes = 0L
            var lastRendered = 0L
            var lastT = nowMs()
            while (!ended.get()) {
                try { Thread.sleep(1_000) } catch (e: InterruptedException) { return@Thread }
                if (ended.get()) return@Thread
                val now = nowMs()
                if (now - lastHeardMs > 6_000) {
                    RxLog.w(TAG, "No data from the phone for 6 s")
                    finish("Lost the connection to the phone.")
                    return@Thread
                }
                send(Ping(id++, MonotonicClock.nowUs()))
                val v = video
                val dt = (now - lastT).coerceAtLeast(1)
                val rendered = v?.framesRendered ?: 0
                val fps = (rendered - lastRendered) * 1000f / dt
                val kbps = ((bytesIn - lastBytes) * 8 / dt).toInt()
                lastBytes = bytesIn; lastRendered = rendered; lastT = now
                val queueMs = (v?.queue?.spanUs() ?: 0) / 1000
                val stats = Stats(
                    framesReceived = v?.framesReceived ?: 0,
                    framesRendered = rendered,
                    framesDropped = v?.framesDropped ?: 0,
                    bufferedMs = queueMs.toInt(),
                    avgDecodeMs = v?.avgDecodeMs ?: 0f,
                    renderFps = fps,
                )
                send(stats)
                val cfg = videoConfig
                listener.onStats(
                    ReceiverStats(
                        width = cfg?.width ?: 0, height = cfg?.height ?: 0,
                        renderFps = fps, bitrateKbps = kbps, rttMs = rttMs,
                        latencyEstimateMs = rttMs / 2 + queueMs + (v?.avgDecodeMs ?: 0f).toLong(),
                        dropped = stats.framesDropped, avgDecodeMs = stats.avgDecodeMs,
                        audio = audio?.active == true,
                    )
                )
            }
        }, "FitCastRx-Timer").apply { isDaemon = true; start() }
    }

    // Ends the session from the TV side (Back button, app closing)
    fun stop(reason: String) {
        if (::writer.isInitialized) send(Bye(Bye.Reason.SHUTDOWN, reason))
        finish(reason)
    }

    private fun finish(reason: String?) {
        if (ended.getAndSet(true)) return
        try { socket.close() } catch (ignored: IOException) {}
        timer?.interrupt()
        video?.release()
        audio?.release()
        video = null
        audio = null
        listener.onEnded(reason)
    }

    private fun nowMs() = System.nanoTime() / 1_000_000

    companion object {
        private const val TAG = "Session"
    }
}
