package com.fitcast.sender.session

import android.Manifest
import android.content.Context
import android.content.pm.PackageManager
import android.hardware.display.DisplayManager
import android.hardware.display.VirtualDisplay
import android.media.MediaCodec
import android.media.MediaFormat
import android.media.projection.MediaProjection
import android.os.Build
import android.os.Handler
import android.os.HandlerThread
import android.provider.Settings
import com.fitcast.protocol.AudioConfig
import com.fitcast.protocol.Bye
import com.fitcast.protocol.DisplayInfo
import com.fitcast.protocol.HandshakeResult
import com.fitcast.protocol.Hello
import com.fitcast.protocol.HelloAck
import com.fitcast.protocol.Notice
import com.fitcast.protocol.PacketFlags
import com.fitcast.protocol.VideoConfig
import com.fitcast.protocol.VideoLimits
import com.fitcast.sender.audio.AudioCaptureEncoder
import com.fitcast.sender.audio.PhoneAudioMuter
import com.fitcast.sender.compat.DisplayMetricsReader
import com.fitcast.sender.compat.DisplaySnapshot
import com.fitcast.sender.compat.EncodeConfig
import com.fitcast.sender.compat.EncoderMemory
import com.fitcast.sender.compat.EncoderProbe
import com.fitcast.sender.compat.QualityLadder
import com.fitcast.sender.compat.QualityLevel
import com.fitcast.sender.net.AdaptiveBitrate
import com.fitcast.sender.net.ReceiverEndpoint
import com.fitcast.sender.net.StreamConnection
import com.fitcast.sender.net.TrustedReceivers
import com.fitcast.sender.settings.SenderSettings
import com.fitcast.sender.util.FcLog
import com.fitcast.sender.video.CropMode
import com.fitcast.sender.video.Mp4Recorder
import com.fitcast.sender.video.NormRect
import com.fitcast.sender.video.VideoEncoder
import com.fitcast.sender.video.gl.GlCropRenderer
import java.nio.ByteBuffer
import java.util.concurrent.Executors
import java.util.concurrent.ScheduledExecutorService
import java.util.concurrent.TimeUnit
import kotlin.math.max
import kotlin.math.roundToInt

// One mirroring (or test-recording) session
class MirrorSession(
    context: Context,
    private val projection: MediaProjection,
    private val target: MirrorTarget,
    // Called once when the session has fully ended (the service then stops itself)
    private val onEnded: () -> Unit,
) {
    private val appContext = context.applicationContext
    private val exec: ScheduledExecutorService = Executors.newSingleThreadScheduledExecutor { r ->
        Thread(r, "FitCast-Session")
    }
    private val callbackThread = HandlerThread("FitCast-Callbacks").apply { start() }
    private val callbackHandler = Handler(callbackThread.looper)

    private val displayReader = DisplayMetricsReader(appContext)
    private val memory = EncoderMemory(appContext)
    private val trusted = TrustedReceivers(appContext)
    private val screenKeeper = ScreenKeeper(appContext)
    private val muter = PhoneAudioMuter(appContext)
    // When we muted the phone (uptime ms); 0 = not yet
    private var mutedAtMs = 0L
    private var muteVerified = false

    private var stopping = false
    private var renderer: GlCropRenderer? = null
    private var virtualDisplay: VirtualDisplay? = null
    @Volatile private var encoder: VideoEncoder? = null
    private var audio: AudioCaptureEncoder? = null
    @Volatile private var connection: StreamConnection? = null
    @Volatile private var recorder: Mp4Recorder? = null
    private var unregisterDisplayListener: (() -> Unit)? = null

    private var receiverAspect = 16f / 9f
    private var receiverLimits = VideoLimits(1920, 1080, 60)
    private var ladder: List<QualityLevel> = emptyList()
    private var currentLevel: QualityLevel? = null
    private var abr: AdaptiveBitrate? = null
    private var captureW = 0
    private var captureH = 0
    private var snapshot: DisplaySnapshot? = null
    private var contentSizeFromCallback = false

    @Volatile private var lastVideoConfig: VideoConfig? = null
    @Volatile private var lastAudioConfig: AudioConfig? = null
    private var encoderStartedAtMs = 0L
    @Volatile private var framesDrawn = 0L
    private var framesDrawnAtEncoderStart = 0L
    private var reconnectDeadlineMs = 0L
    private var recordUntilMs = 0L

    // Stats bookkeeping
    private var lastStatsMs = 0L
    private var lastFrames = 0L
    private var lastBytes = 0L
    @Volatile private var cropDescription = ""
    @Volatile private var effectiveCrop = CropMode.NONE
    private var encoderRestarts = 0
    private var maxCaptureShortSide = 1080

    // ---- Public API (any thread) ---------------------------------------------------------

    fun start() = post { startInternal() }

    fun stop(message: String? = null) = post { stopInternal(message, Bye(Bye.Reason.USER_STOPPED)) }

    fun setCropMode(mode: CropMode) = post { applyCropConfig(mode) }

    // Forget the detected video area and fit again (Auto mode)
    fun refit() = post { renderer?.refit() }

    // Runs [block] on the session thread; silently ignored once the session has ended
    private fun post(block: () -> Unit) {
        try {
            exec.execute(block)
        } catch (e: java.util.concurrent.RejectedExecutionException) {
            // Session already shut down: late callbacks from codecs/sockets are expected and harmless.
        }
    }

    // ---- Session thread -------------------------------------------------------------------

    private fun startInternal() {
        SessionRepository.update {
            it.copy(phase = Phase.STARTING, targetName = target.displayName, message = null, notice = null, pairingNeededFor = null)
        }
        try {
            projection.registerCallback(projectionCallback, callbackHandler)

            when (target) {
                is MirrorTarget.Receiver -> try {
                    if (!connectToReceiver(target.endpoint, target.pairingCode, initial = true)) return
                } catch (e: java.io.IOException) {
                    FcLog.w(TAG, "Could not reach ${target.endpoint.host}:${target.endpoint.port}", e)
                    stopInternal(
                        "Could not reach ${target.endpoint.name} (${target.endpoint.host}:${target.endpoint.port}). " +
                            "Check that FitCast Receiver is open on the TV and both devices are on the same Wi-Fi.",
                        null,
                    )
                    return
                }
                is MirrorTarget.RecordClip -> {
                    receiverAspect = 16f / 9f
                    receiverLimits = VideoLimits(1920, 1080, 60)
                    recorder = Mp4Recorder(appContext).also { it.open() }
                    recordUntilMs = nowMs() + target.seconds * 1000L
                }
            }

            val prefs = SenderSettings.current
            ladder = QualityLadder.candidates(
                receiverLimits.maxWidth, receiverLimits.maxHeight, receiverLimits.maxFps,
                prefs.maxHeight, effectiveMaxFps(),
            )
            FcLog.i(TAG, "Receiver aspect ${"%.3f".format(receiverAspect)}, limits $receiverLimits, ladder $ladder")

            // Capture pipeline.
            val snap = displayReader.read()
            snapshot = snap
            FcLog.i(TAG, "Display: ${snap.describe()}")
            // Capture no larger than the encode size needs
            maxCaptureShortSide = ladder.firstOrNull()?.height ?: 1080
            val (cw, ch) = capCaptureSize(snap.widthPx, snap.heightPx, maxCaptureShortSide)
            captureW = cw
            captureH = ch
            val r = GlCropRenderer(rendererListener)
            renderer = r
            val inputSurface = r.start(cw, ch)
            applyCropConfig(prefs.cropMode)
            virtualDisplay = projection.createVirtualDisplay(
                "FitCast", cw, ch, snap.densityDpi,
                DisplayManager.VIRTUAL_DISPLAY_FLAG_AUTO_MIRROR,
                inputSurface, null, callbackHandler,
            ) ?: error("createVirtualDisplay returned null")

            if (!startEncoderWithFallback(memoryStartLevel())) {
                stopInternal("This phone's video encoder could not be started. Use \"Copy diagnostics\" and send it to the developer.", Bye(Bye.Reason.ERROR))
                return
            }
            abr = AdaptiveBitrate(encoder?.config?.bitrate ?: 8_000_000)

            if (target is MirrorTarget.Receiver) startAudioIfAllowed()

            screenKeeper.start()
            unregisterDisplayListener = displayReader.listen(callbackHandler) { s -> post { onDisplayChanged(s) } }
            exec.scheduleWithFixedDelay({ tick() }, 500, 500, TimeUnit.MILLISECONDS)

            SessionRepository.update {
                it.copy(phase = if (target is MirrorTarget.RecordClip) Phase.RECORDING else Phase.STREAMING)
            }
        } catch (t: Throwable) {
            FcLog.e(TAG, "Session failed to start", t)
            stopInternal("Could not start: ${t.message ?: t.javaClass.simpleName}", Bye(Bye.Reason.ERROR))
        }
    }

    // Connects + handshakes
    private fun connectToReceiver(endpoint: ReceiverEndpoint, pairingCode: String, initial: Boolean): Boolean {
        val conn = StreamConnection(endpoint, connectionListener)
        return when (val result = conn.connect(buildHello(endpoint, pairingCode))) {
            is HandshakeResult.Rejected -> {
                val ack = result.ack
                FcLog.w(TAG, "Receiver refused: ${ack.status} ${ack.message}")
                val needsCode = ack.status == HelloAck.Status.PAIRING_REQUIRED || ack.status == HelloAck.Status.BAD_PAIRING_CODE
                if (needsCode) trusted.forget(endpoint)
                val msg = when (ack.status) {
                    HelloAck.Status.BAD_PAIRING_CODE -> "Wrong pairing code. Check the code shown on the TV."
                    HelloAck.Status.PAIRING_REQUIRED -> "Enter the pairing code shown on the TV."
                    HelloAck.Status.BUSY -> "The TV is already showing another phone."
                    else -> ack.message.ifEmpty { "The TV refused the connection (${ack.status})." }
                }
                SessionRepository.update { it.copy(pairingNeededFor = if (needsCode) endpoint else null) }
                stopInternal(msg, null)
                false
            }
            is HandshakeResult.Accepted -> {
                if (result.ack.pairingToken.isNotEmpty()) trusted.save(endpoint, result.ack.pairingToken)
                val rx = result.receiver
                receiverAspect = rx.display.aspectRatio.takeIf { it in 0.3f..4f } ?: (16f / 9f)
                receiverLimits = rx.videoLimits
                FcLog.i(TAG, "Receiver ${rx.deviceName} (${rx.deviceModel}): display ${rx.display}, decode ${rx.videoLimits}, codecs ${rx.videoCodecs}")
                if (!initial) {
                    // Configs go first, then the connection is published to the encoder threads.
                    lastVideoConfig?.let { conn.sendMessage(it) }
                    lastAudioConfig?.let { conn.sendMessage(it) }
                }
                connection = conn
                if (!initial) {
                    encoder?.requestKeyFrame()
                    renderer?.requestRedraw()
                }
                true
            }
        }
    }

    private fun buildHello(endpoint: ReceiverEndpoint, pairingCode: String): Hello {
        val snap = displayReader.read()
        val (maxW, maxH, maxFps) = EncoderProbe.maxCapability()
        return Hello(
            role = Hello.Role.SENDER,
            deviceName = deviceName(appContext),
            deviceModel = "${Build.MANUFACTURER} ${Build.MODEL}",
            pairingCode = pairingCode,
            pairingToken = if (pairingCode.isEmpty()) trusted.tokenFor(endpoint) else "",
            display = DisplayInfo(snap.widthPx, snap.heightPx, snap.densityDpi, snap.refreshRateHz),
            videoLimits = VideoLimits(maxW, maxH, maxFps),
            videoCodecs = listOf(MediaFormat.MIMETYPE_VIDEO_AVC),
            audioCodecs = listOf(MediaFormat.MIMETYPE_AUDIO_AAC),
        )
    }

    // Frame-rate cap: the user's choice, or 30 fps on low-memory phones when set to Auto
    private fun effectiveMaxFps(): Int {
        val user = SenderSettings.current.maxFps
        if (user > 0) return user
        val am = appContext.getSystemService(android.app.ActivityManager::class.java)
        val mem = android.app.ActivityManager.MemoryInfo().also { am.getMemoryInfo(it) }
        val lowEnd = am.isLowRamDevice || mem.totalMem < 4_500_000_000L
        if (lowEnd) FcLog.i(TAG, "Low-memory phone (${mem.totalMem / 1_000_000} MB): capping at 30 fps")
        return if (lowEnd) 30 else 0
    }

    private fun memoryStartLevel(): QualityLevel? = memory.load()?.level?.takeIf { it in ladder }

    // Tries encoders (hardware first) × ladder levels (best first) until one starts
    private fun startEncoderWithFallback(startLevel: QualityLevel?): Boolean {
        val encoders = EncoderProbe.encoders()
        if (encoders.isEmpty()) {
            FcLog.e(TAG, "No H.264 encoder found")
            return false
        }
        val remembered = memory.load()
        val ordered = if (remembered != null) {
            encoders.sortedByDescending { it.name == remembered.encoderName }
        } else encoders
        val levels = if (startLevel != null) QualityLadder.candidates(
            receiverLimits.maxWidth, receiverLimits.maxHeight, receiverLimits.maxFps,
            SenderSettings.current.maxHeight, effectiveMaxFps(), startLevel,
        ) else ladder

        for (trustCaps in listOf(true, false)) {
            for (info in ordered) {
                for (level in levels) {
                    for (align in listOf(info.alignment, max(16, info.alignment)).distinct()) {
                        val (w, h) = QualityLadder.outputSize(level.height, receiverAspect, align)
                        if (trustCaps && !info.supports(w, h, level.fps)) {
                            FcLog.d(TAG, "Skip ${info.name} ${w}x$h@${level.fps}: not in capability table")
                            continue
                        }
                        val bitrate = QualityLadder.defaultBitrate(w, h, level.fps, SenderSettings.current.bitrateMbps)
                        val cfg = EncodeConfig(w, h, level.fps, bitrate, level)
                        val e = VideoEncoder(videoSink)
                        try {
                            e.start(info, cfg)
                        } catch (ex: Exception) {
                            FcLog.w(TAG, "Fallback: ${info.name} $cfg failed (${ex.cause?.message ?: ex.message})")
                            e.release()
                            continue
                        }
                        encoder = e
                        currentLevel = level
                        memory.save(info.name, level, align)
                        encoderStartedAtMs = nowMs()
                        framesDrawnAtEncoderStart = framesDrawn
                        renderer?.setOutput(e.inputSurface, w, h, level.fps)
                        SessionRepository.update {
                            it.copy(stats = it.stats.copy(encodeSize = "${w}x$h@${level.fps}", encoderName = info.name))
                        }
                        return true
                    }
                }
            }
        }
        return false
    }

    // Replaces the running encoder (resolution change or encoder failure)
    private fun restartEncoder(level: QualityLevel?, reason: String): Boolean {
        if (++encoderRestarts > MAX_ENCODER_RESTARTS) {
            stopInternal("The video encoder keeps failing on this phone ($reason).", Bye(Bye.Reason.ERROR))
            return false
        }
        FcLog.i(TAG, "Restarting encoder at ${level ?: "next working level"}: $reason")
        renderer?.setOutput(null, 0, 0, 0)
        encoder?.release()
        encoder = null
        val ok = startEncoderWithFallback(level)
        if (!ok) stopInternal("The video encoder stopped working ($reason).", Bye(Bye.Reason.ERROR))
        return ok
    }

    private fun startAudioIfAllowed() {
        if (!SenderSettings.current.audioEnabled) return
        val granted = appContext.checkSelfPermission(Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED
        if (!granted) {
            FcLog.i(TAG, "RECORD_AUDIO not granted: mirroring video only")
            return
        }
        val a = AudioCaptureEncoder(audioSink)
        try {
            a.start(projection)
            audio = a
            SessionRepository.update { it.copy(stats = it.stats.copy(audioActive = true)) }
        } catch (e: Exception) {
            FcLog.w(TAG, "Audio capture unavailable, continuing video-only", e)
            a.release()
        }
    }

    private fun applyCropConfig(mode: CropMode) {
        val snap = snapshot ?: displayReader.read()
        val region = if (contentSizeFromCallback) NormRect.FULL else snap.safeRegion
        renderer?.setCropConfig(mode, receiverAspect, region)
    }

    private fun onDisplayChanged(s: DisplaySnapshot) {
        if (stopping) return
        snapshot = s
        FcLog.i(TAG, "Display changed: ${s.describe()}")
        if (!contentSizeFromCallback) resizeCapture(s.widthPx, s.heightPx)
        applyCropConfig(SenderSettings.current.cropMode)
    }

    private fun resizeCapture(w: Int, h: Int) {
        val (cw, ch) = capCaptureSize(w, h, maxCaptureShortSide)
        if (cw == captureW && ch == captureH) return
        captureW = cw
        captureH = ch
        val dpi = snapshot?.densityDpi ?: 320
        try {
            virtualDisplay?.resize(cw, ch, dpi)
        } catch (e: Exception) {
            FcLog.w(TAG, "VirtualDisplay.resize failed", e)
        }
        renderer?.setCaptureSize(cw, ch)
        SessionRepository.update { it.copy(stats = it.stats.copy(captureSize = "${cw}x$ch")) }
    }

    // Periodic work: stats, adaptive bitrate, encoder watchdog, end of test recording
    private fun tick() {
        if (stopping) return
        val now = nowMs()
        val enc = encoder
        val conn = connection

        // Encoder watchdog: frames are being drawn but the encoder produces nothing.
        if (enc != null && enc.framesEncoded == 0L && now - encoderStartedAtMs > 4_000 &&
            framesDrawn - framesDrawnAtEncoderStart > 30
        ) {
            FcLog.w(TAG, "Encoder ${enc.encoderName} produced no output; falling back")
            memory.clear()
            val lower = currentLevel?.let { QualityLadder.lower(it, ladder) }
            if (restartEncoder(lower, "no output")) abr = AdaptiveBitrate(encoder?.config?.bitrate ?: 8_000_000)
            return
        }

        // Adaptive bitrate.
        val backlog = conn?.queue?.backlogMs() ?: 0L
        val rtt = conn?.rttMs ?: 0L
        val a = abr
        if (conn != null && a != null && enc != null && SenderSettings.current.adaptiveBitrate) {
            when (val action = a.onSample(now, backlog, rtt)) {
                is AdaptiveBitrate.Action.SetBitrate -> enc.setBitrate(action.bitrate)
                AdaptiveBitrate.Action.LowerResolution -> currentLevel?.let { QualityLadder.lower(it, ladder) }?.let { lower ->
                    encoderRestarts = 0 // deliberate quality changes don't count as failures
                    if (restartEncoder(lower, "network congested")) {
                        a.resetForNewResolution(encoder?.config?.bitrate ?: 0, now, dropped = true)
                    }
                }
                AdaptiveBitrate.Action.RaiseResolution -> currentLevel?.let { QualityLadder.higher(it, ladder) }?.let { higher ->
                    encoderRestarts = 0
                    if (restartEncoder(higher, "network recovered")) {
                        a.resetForNewResolution(encoder?.config?.bitrate ?: 0, now, dropped = false)
                    }
                }
                null -> Unit
            }
        }

        manageSoundRouting(now)

        // Stats, once a second.
        if (now - lastStatsMs >= 1_000) {
            val e = encoder
            val frames = e?.framesEncoded ?: 0
            val bytes = conn?.bytesSent ?: (e?.bytesEncoded ?: 0)
            val dt = (now - lastStatsMs).coerceAtLeast(1)
            val fps = if (lastStatsMs == 0L) 0 else (((frames - lastFrames).coerceAtLeast(0)) * 1000 / dt).toInt()
            val kbps = if (lastStatsMs == 0L) 0 else (((bytes - lastBytes).coerceAtLeast(0)) * 8 / dt).toInt()
            lastFrames = frames
            lastBytes = bytes
            lastStatsMs = now
            val rx = conn?.lastStats
            SessionRepository.update {
                it.copy(
                    stats = it.stats.copy(
                        fps = fps, bitrateKbps = kbps, rttMs = rtt, backlogMs = backlog,
                        encodeSize = e?.config?.let { c -> "${c.width}x${c.height}@${c.fps}" } ?: it.stats.encodeSize,
                        captureSize = "${captureW}x$captureH",
                        cropMode = effectiveCrop, cropDescription = cropDescription,
                        receiverFps = rx?.renderFps ?: 0f, receiverDropped = rx?.framesDropped ?: 0,
                        senderDropped = conn?.queue?.droppedVideo ?: 0,
                    ),
                )
            }
        }

        if (target is MirrorTarget.RecordClip && now >= recordUntilMs) {
            stopInternal(null, null)
        }
    }

    // Sound on the TV only
    private fun manageSoundRouting(nowMs: Long) {
        val a = audio ?: return
        val uptime = android.os.SystemClock.uptimeMillis()
        if (!muter.isMuted && !muteVerified && mutedAtMs == 0L) {
            // Wait until something is actually playing, so the check below is meaningful.
            if (a.lastSoundMs > 0 && uptime - a.lastSoundMs < 1_000) {
                muter.mute()
                mutedAtMs = uptime
            }
            return
        }
        if (muter.isMuted && !muteVerified) {
            when {
                a.lastSoundMs > mutedAtMs + 300 -> {
                    muteVerified = true
                    FcLog.i(TAG, "Sound reaches the TV with the phone muted")
                }
                uptime - mutedAtMs > 3_000 -> {
                    FcLog.w(TAG, "Capture went silent after muting the phone: unmuting (sound will play on both)")
                    muter.unmute()
                    muteVerified = true // don't retry this session
                    SessionRepository.update {
                        it.copy(message = "On this phone the sound can't play on the TV only, so it plays on both.")
                    }
                }
            }
        }
    }

    private fun scheduleReconnect(endpoint: ReceiverEndpoint) {
        if (stopping) return
        if (reconnectDeadlineMs == 0L) reconnectDeadlineMs = nowMs() + 60_000
        SessionRepository.update { it.copy(phase = Phase.RECONNECTING, message = "Connection lost. Reconnecting…") }
        exec.schedule(Runnable {
            if (stopping) return@Runnable
            try {
                if (connectToReceiver(endpoint, "", initial = false)) {
                    reconnectDeadlineMs = 0L
                    SessionRepository.update { it.copy(phase = Phase.STREAMING, message = null) }
                    FcLog.i(TAG, "Reconnected")
                }
            } catch (e: Exception) {
                if (nowMs() > reconnectDeadlineMs) {
                    stopInternal("Lost the connection to the TV and could not reconnect.", null)
                } else {
                    FcLog.d(TAG, "Reconnect attempt failed: ${e.message}")
                    scheduleReconnect(endpoint)
                }
            }
        }, 2, TimeUnit.SECONDS)
    }

    private fun stopInternal(message: String?, bye: Bye?) {
        if (stopping) return
        stopping = true
        SessionRepository.update { it.copy(phase = Phase.STOPPING) }
        FcLog.i(TAG, "Stopping session" + (message?.let { ": $it" } ?: ""))
        // Reverse order of start; every step guarded so one failure doesn't leak the rest.
        safe { unregisterDisplayListener?.invoke() }
        safe { screenKeeper.stop() }
        safe { audio?.release() }
        safe { muter.unmute() }
        safe { connection?.close(bye) }
        connection = null
        safe { renderer?.setOutput(null, 0, 0, 0) }
        safe { encoder?.release() }
        encoder = null
        safe { virtualDisplay?.release() }
        virtualDisplay = null
        safe { renderer?.release() }
        renderer = null
        var savedUri: android.net.Uri? = null
        safe { savedUri = recorder?.close() }
        recorder = null
        safe { projection.unregisterCallback(projectionCallback) }
        safe { projection.stop() }
        val finalMessage = message ?: if (target is MirrorTarget.RecordClip) {
            if (savedUri != null) "Test clip saved to Movies/FitCast." else "The test clip was empty (nothing was captured)."
        } else null
        SessionRepository.update {
            it.copy(
                phase = Phase.IDLE, message = finalMessage, notice = null,
                lastRecording = savedUri ?: it.lastRecording,
                stats = it.stats.copy(audioActive = false),
            )
        }
        exec.shutdown()
        callbackThread.quitSafely()
        onEnded()
    }

    private inline fun safe(block: () -> Unit) {
        try { block() } catch (t: Throwable) { FcLog.w(TAG, "Cleanup step failed", t) }
    }

    // ---- Callbacks -----------------------------------------------------------------------

    private val projectionCallback = object : MediaProjection.Callback() {
        override fun onStop() {
            post { stopInternal("Screen sharing ended.", Bye(Bye.Reason.CAPTURE_ENDED)) }
        }

        // Android 14+: size of the captured content (whole screen or the single shared app)
        override fun onCapturedContentResize(width: Int, height: Int) {
            post {
                if (stopping || width <= 0 || height <= 0) return@post
                contentSizeFromCallback = true
                FcLog.i(TAG, "Captured content size: ${width}x$height")
                resizeCapture(width, height)
                applyCropConfig(SenderSettings.current.cropMode)
            }
        }

        // Android 14+: the shared app was hidden/shown (single-app sharing)
        override fun onCapturedContentVisibilityChanged(isVisible: Boolean) {
            post {
                val notice = if (isVisible) Notice(Notice.Kind.CLEAR)
                else Notice(Notice.Kind.CONTENT_HIDDEN, "The shared app isn't visible on the phone right now.")
                connection?.sendMessage(notice)
                SessionRepository.update { it.copy(notice = if (isVisible) null else notice.message) }
            }
        }
    }

    private val rendererListener = object : GlCropRenderer.Listener {
        override fun onFrameDrawn() {
            framesDrawn++
        }

        override fun onCropChanged(effectiveMode: CropMode, rect: NormRect) {
            effectiveCrop = effectiveMode
            cropDescription = if (rect.isFull) "full frame" else
                "x ${pct(rect.left)}–${pct(rect.right)}, y ${pct(rect.top)}–${pct(rect.bottom)}"
        }

    }

    private val videoSink = object : VideoEncoder.Sink {
        override fun onVideoFormat(config: VideoConfig, format: MediaFormat) {
            lastVideoConfig = config
            connection?.sendMessage(config)
            recorder?.onFormat(format)
        }

        override fun onVideoFrame(buffer: ByteBuffer, info: MediaCodec.BufferInfo, keyFrame: Boolean) {
            connection?.sendVideo(buffer, if (keyFrame) PacketFlags.KEY_FRAME else 0, info.presentationTimeUs)
            recorder?.onFrame(buffer, info, keyFrame)
        }

        override fun onVideoEncoderError(error: Throwable) {
            post {
                if (stopping) return@post
                memory.clear()
                val lower = currentLevel?.let { QualityLadder.lower(it, ladder) }
                if (restartEncoder(lower, "encoder error: ${error.message}")) abr = AdaptiveBitrate(encoder?.config?.bitrate ?: 8_000_000)
            }
        }
    }

    private val audioSink = object : AudioCaptureEncoder.Sink {
        override fun onAudioConfig(config: AudioConfig) {
            lastAudioConfig = config
            connection?.sendMessage(config)
        }

        override fun onAudioFrame(buffer: ByteBuffer, info: MediaCodec.BufferInfo) {
            connection?.sendAudio(buffer, info.presentationTimeUs)
        }

        override fun onAudioError(error: Throwable) {
            post {
                safe { audio?.release() }
                safe { muter.unmute() }
                audio = null
                SessionRepository.update { it.copy(stats = it.stats.copy(audioActive = false)) }
            }
        }
    }

    private val connectionListener = object : StreamConnection.Listener {
        override fun onKeyFrameRequested() {
            encoder?.requestKeyFrame()
            renderer?.requestRedraw()
        }

        override fun onDisconnected(bye: Bye?, error: Throwable?) {
            post {
                if (stopping) return@post
                val endpoint = (target as? MirrorTarget.Receiver)?.endpoint ?: return@post
                connection = null
                if (bye != null && bye.reason != Bye.Reason.ERROR) {
                    stopInternal("The TV ended the session.", null)
                } else {
                    scheduleReconnect(endpoint)
                }
            }
        }
    }

    companion object {
        private const val TAG = "Session"
        private const val MAX_ENCODER_RESTARTS = 4

        private fun pct(v: Float) = "${(v * 100).roundToInt()}%"
        private fun nowMs() = System.nanoTime() / 1_000_000

        // Scales the capture down (keeping the aspect) so its short side is at most [maxShortSide]
        fun capCaptureSize(w: Int, h: Int, maxShortSide: Int): Pair<Int, Int> {
            val shortSide = minOf(w, h)
            if (shortSide <= maxShortSide || shortSide <= 0) return (w and 1.inv()) to (h and 1.inv())
            val scale = maxShortSide.toFloat() / shortSide
            return ((w * scale).roundToInt() and 1.inv()) to ((h * scale).roundToInt() and 1.inv())
        }

        fun deviceName(context: Context): String =
            Settings.Global.getString(context.contentResolver, Settings.Global.DEVICE_NAME)?.takeIf { it.isNotBlank() }
                ?: "${Build.MANUFACTURER.replaceFirstChar { it.uppercase() }} ${Build.MODEL}"
    }
}
