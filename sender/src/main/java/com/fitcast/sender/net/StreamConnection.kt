package com.fitcast.sender.net

import com.fitcast.protocol.Bye
import com.fitcast.protocol.Handshake
import com.fitcast.protocol.HandshakeResult
import com.fitcast.protocol.Hello
import com.fitcast.protocol.Message
import com.fitcast.protocol.MonotonicClock
import com.fitcast.protocol.Packet
import com.fitcast.protocol.PacketReader
import com.fitcast.protocol.PacketType
import com.fitcast.protocol.PacketWriter
import com.fitcast.protocol.Ping
import com.fitcast.protocol.Pong
import com.fitcast.protocol.RequestKeyframe
import com.fitcast.protocol.Stats
import com.fitcast.sender.util.FcLog
import java.io.BufferedInputStream
import java.io.BufferedOutputStream
import java.io.IOException
import java.net.InetSocketAddress
import java.net.Socket
import java.nio.ByteBuffer
import java.util.concurrent.atomic.AtomicBoolean

// One TCP connection to a receiver
class StreamConnection(
    val endpoint: ReceiverEndpoint,
    private val listener: Listener,
) {
    interface Listener {
        fun onKeyFrameRequested()
        fun onReceiverStats(stats: Stats) {}
        // The link is gone
        fun onDisconnected(bye: Bye?, error: Throwable?)
    }

    val queue = SendQueue()
    private var socket: Socket? = null
    private lateinit var writer: PacketWriter
    private val closed = AtomicBoolean(false)
    private val threads = mutableListOf<Thread>()

    @Volatile var rttMs: Long = 0
        private set
    @Volatile private var lastHeardMs = 0L
    @Volatile var lastStats: Stats? = null
        private set
    val bytesSent: Long get() = if (::writer.isInitialized) writer.bytesWritten else 0L

    // Connects and runs the handshake (blocking, call off the main thread)
    @Throws(IOException::class)
    fun connect(hello: Hello, timeoutMs: Int = 5_000): HandshakeResult {
        val s = Socket()
        socket = s
        try {
            s.tcpNoDelay = true
            // A small kernel send buffer keeps congestion visible in OUR queue
            s.sendBufferSize = 128 * 1024
            s.connect(InetSocketAddress(endpoint.host, endpoint.port), timeoutMs)
            s.soTimeout = 8_000 // handshake must not hang forever
            val reader = PacketReader(BufferedInputStream(s.getInputStream(), 16 * 1024))
            writer = PacketWriter(BufferedOutputStream(s.getOutputStream(), 64 * 1024))
            val result = Handshake.asSender(reader, writer, hello)
            if (result !is HandshakeResult.Accepted) {
                closeSocket()
                return result
            }
            s.soTimeout = 0 // liveness is tracked by pings from now on
            lastHeardMs = nowMs()
            queue.onKeyFrameNeeded = { listener.onKeyFrameRequested() }
            startThreads(reader)
            FcLog.i(TAG, "Connected to ${endpoint.name} (${endpoint.host}:${endpoint.port})")
            return result
        } catch (e: IOException) {
            closeSocket()
            throw e
        }
    }

    private fun startThreads(reader: PacketReader) {
        threads += Thread({ writeLoop() }, "FitCast-NetWrite")
        threads += Thread({ readLoop(reader) }, "FitCast-NetRead")
        threads += Thread({ pingLoop() }, "FitCast-Ping")
        threads.forEach { it.isDaemon = true; it.start() }
    }

    fun sendMessage(message: Message, urgent: Boolean = false) = queue.offerControl(message.type, message.encode(), urgent)

    fun sendVideo(buffer: ByteBuffer, flags: Int, ptsUs: Long) = queue.offerMedia(PacketType.VIDEO_FRAME, buffer, flags, ptsUs)

    fun sendAudio(buffer: ByteBuffer, ptsUs: Long) = queue.offerMedia(PacketType.AUDIO_FRAME, buffer, 0, ptsUs)

    private fun writeLoop() {
        try {
            while (!closed.get()) {
                val item = queue.take(500) ?: continue
                try {
                    writer.write(item.type, item.data, 0, item.length, item.flags, item.ptsUs)
                } finally {
                    queue.recycle(item)
                }
            }
        } catch (e: IOException) {
            fail(null, e)
        }
    }

    private fun readLoop(reader: PacketReader) {
        val packet = Packet()
        try {
            while (!closed.get()) {
                if (!reader.read(packet)) {
                    fail(null, IOException("Receiver closed the connection"))
                    return
                }
                lastHeardMs = nowMs()
                when (val msg = Message.decode(packet)) {
                    is Pong -> rttMs = (MonotonicClock.nowUs() - msg.pingSentAtUs) / 1000
                    is Ping -> sendMessage(Pong(msg.id, msg.sentAtUs, MonotonicClock.nowUs()), urgent = true)
                    is RequestKeyframe -> listener.onKeyFrameRequested()
                    is Stats -> {
                        lastStats = msg
                        listener.onReceiverStats(msg)
                    }
                    is Bye -> {
                        FcLog.i(TAG, "Receiver said BYE: ${msg.reason} ${msg.message}")
                        fail(msg, null)
                        return
                    }
                    else -> Unit // unknown / unexpected types are ignored
                }
            }
        } catch (e: IOException) {
            fail(null, e)
        }
    }

    private fun pingLoop() {
        var id = 0
        while (!closed.get()) {
            sendMessage(Ping(id++, MonotonicClock.nowUs()), urgent = true)
            try {
                Thread.sleep(1_000)
            } catch (e: InterruptedException) {
                return
            }
            if (nowMs() - lastHeardMs > DEAD_AFTER_MS) {
                fail(null, IOException("No response from the TV for ${DEAD_AFTER_MS / 1000} s"))
                return
            }
        }
    }

    private fun fail(bye: Bye?, error: Throwable?) {
        if (closed.getAndSet(true)) return
        if (error != null) FcLog.w(TAG, "Connection lost: ${error.message}")
        teardown()
        listener.onDisconnected(bye, error)
    }

    // Closes the connection, telling the receiver why
    fun close(bye: Bye? = Bye(Bye.Reason.USER_STOPPED)) {
        if (closed.getAndSet(true)) return
        if (bye != null && ::writer.isInitialized) {
            try { writer.write(bye) } catch (ignored: IOException) {}
        }
        teardown()
    }

    private fun teardown() {
        queue.close()
        closeSocket()
        threads.filter { it != Thread.currentThread() }.forEach { it.interrupt() }
    }

    private fun closeSocket() {
        try { socket?.close() } catch (ignored: IOException) {}
    }

    private fun nowMs() = System.nanoTime() / 1_000_000

    companion object {
        private const val TAG = "Net"
        private const val DEAD_AFTER_MS = 6_000L
    }
}
