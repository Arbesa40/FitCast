package com.fitcast.receiver

import android.app.Activity
import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.graphics.drawable.StateListDrawable
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.util.TypedValue
import android.view.Gravity
import android.view.KeyEvent
import android.view.Surface
import android.view.SurfaceHolder
import android.view.SurfaceView
import android.view.View
import android.view.ViewGroup
import android.view.WindowManager
import android.widget.ImageView
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.TextView
import com.fitcast.protocol.DisplayInfo
import com.fitcast.protocol.Hello
import com.fitcast.protocol.Notice
import com.fitcast.protocol.Protocol
import com.fitcast.receiver.media.DecoderCaps
import com.fitcast.receiver.net.ReceiverServer
import com.fitcast.receiver.net.ReceiverSession
import com.fitcast.receiver.net.ReceiverStats
import com.fitcast.receiver.util.RxLog
import java.util.concurrent.Executors
import kotlin.math.abs
import kotlin.math.roundToInt

// The TV app: an idle screen (name, IP, port, pairing code) and a full-screen SurfaceView the decoder renders into
class MainActivity : Activity() {
    private val main = Handler(Looper.getMainLooper())
    private val io = Executors.newSingleThreadExecutor { r -> Thread(r, "FitCastRx-Lifecycle") }
    private lateinit var identity: ReceiverIdentity
    private var server: ReceiverServer? = null
    @Volatile private var surface: Surface? = null
    private var streaming = false
    private var lastBackMs = 0L
    private var videoW = 0
    private var videoH = 0

    private lateinit var root: FrameLayout
    private lateinit var surfaceView: SurfaceView
    private lateinit var idlePanel: LinearLayout
    private lateinit var nameText: TextView
    private lateinit var addressText: TextView
    private lateinit var codeRow: LinearLayout
    private lateinit var statusText: TextView
    private lateinit var overlay: TextView
    private lateinit var noticeText: TextView

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        identity = ReceiverIdentity(this)
        buildUi()
    }

    override fun onStart() {
        super.onStart()
        val s = ReceiverServer(this, identity) { socket ->
            ReceiverSession(socket, identity, ::buildHello, { surface }, sessionListener)
        }
        server = s
        io.execute {
            try {
                s.start()
                main.post { refreshIdleInfo() }
            } catch (e: Exception) {
                RxLog.e(TAG, "Server failed to start", e)
                main.post { statusText.text = "Could not open a network port: ${e.message}" }
            }
        }
    }

    override fun onStop() {
        val s = server
        server = null
        io.execute { s?.stop("The TV app was closed.") }
        showIdle(null)
        super.onStop()
    }

    override fun onDestroy() {
        io.shutdown()
        super.onDestroy()
    }

    // ---- HELLO describing this TV ---------------------------------------------------------

    private fun buildHello(): Hello {
        val (w, h, refresh) = displayMode()
        return Hello(
            role = Hello.Role.RECEIVER,
            deviceName = identity.name,
            deviceModel = "${Build.MANUFACTURER} ${Build.MODEL}",
            display = DisplayInfo(w, h, resources.displayMetrics.densityDpi, refresh),
            videoLimits = DecoderCaps.maxVideo(),
            videoCodecs = DecoderCaps.decodableVideoMimes(),
            audioCodecs = DecoderCaps.decodableAudioMimes(),
        )
    }

    // Physical panel size (a 4K TV often runs its UI at 1080p; the aspect is what matters)
    @Suppress("DEPRECATION")
    private fun displayMode(): Triple<Int, Int, Float> {
        val display = windowManager.defaultDisplay
        val mode = display.mode
        var w = mode.physicalWidth
        var h = mode.physicalHeight
        if (w <= 0 || h <= 0) {
            val p = android.graphics.Point()
            display.getRealSize(p)
            w = p.x; h = p.y
        }
        return Triple(w, h, mode.refreshRate)
    }

    // ---- Session callbacks (background threads → main thread) ----------------------------

    private val sessionListener = object : ReceiverSession.Listener {
        override fun onStreaming(senderName: String) = ui {
            streaming = true
            window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
            idlePanel.visibility = View.GONE
            statusText.text = ""
            showNotice("Casting from $senderName", autoHideMs = 3_000)
        }

        override fun onVideoSize(width: Int, height: Int) = ui {
            videoW = width
            videoH = height
            layoutSurface()
        }

        override fun onNotice(notice: Notice) = ui {
            when (notice.kind) {
                Notice.Kind.CLEAR -> hideNotice()
                // Older phone builds sent a "protected content" notice on dark screens; not shown any more.
                Notice.Kind.BLACK_SCREEN -> Unit
                else -> showNotice(notice.message, autoHideMs = 0)
            }
        }

        override fun onStats(stats: ReceiverStats) = ui { updateOverlay(stats) }

        override fun onPaired() = ui { refreshIdleInfo() }

        override fun onEnded(reason: String?) = ui { showIdle(reason) }
    }

    private fun ui(block: () -> Unit) {
        main.post(block)
    }

    // ---- UI -------------------------------------------------------------------------------

    private fun buildUi() {
        // Black behind the video (letterbox areas stay black); the idle screen has its own background.
        root = FrameLayout(this).apply { setBackgroundColor(Color.BLACK) }

        surfaceView = SurfaceView(this)
        surfaceView.holder.addCallback(object : SurfaceHolder.Callback {
            override fun surfaceCreated(holder: SurfaceHolder) {
                surface = holder.surface
            }

            override fun surfaceChanged(holder: SurfaceHolder, format: Int, width: Int, height: Int) {
                surface = holder.surface
            }

            override fun surfaceDestroyed(holder: SurfaceHolder) {
                surface = null
                // The decoder can't outlive its surface: end the stream cleanly.
                server?.current?.let { s -> io.execute { s.stop("The TV screen was turned off.") } }
            }
        })
        root.addView(surfaceView, FrameLayout.LayoutParams(MATCH, MATCH, Gravity.CENTER))

        // ---- Idle screen ----
        idlePanel = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER_HORIZONTAL
            setPadding(dp(64), dp(40), dp(64), dp(32))
            // Charcoal gradient from the logo's background colour.
            background = GradientDrawable(GradientDrawable.Orientation.TL_BR, intArrayOf(INK_DARK, INK))
        }

        // Brand: logo + wordmark.
        val brand = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        brand.addView(ImageView(this).apply {
            setImageResource(R.drawable.fitcast_logo)
            adjustViewBounds = true
        }, LinearLayout.LayoutParams(WRAP, dp(64)))
        brand.addView(ImageView(this).apply {
            setImageResource(R.drawable.fitcast_wordmark)
            adjustViewBounds = true
        }, LinearLayout.LayoutParams(WRAP, dp(44)).apply { leftMargin = dp(20) })
        idlePanel.addView(brand, LinearLayout.LayoutParams(WRAP, WRAP))

        idlePanel.addView(spacer(40))
        idlePanel.addView(text("Ready to cast", 40f, bold = true))
        idlePanel.addView(spacer(8))
        idlePanel.addView(text("On your phone, open fitcast and choose", 22f, color = MUTED))
        nameText = text("", 30f, bold = true, color = RED).also { idlePanel.addView(it) }

        idlePanel.addView(spacer(36))
        idlePanel.addView(text("PAIRING CODE", 15f, color = MUTED).apply { letterSpacing = 0.2f })
        idlePanel.addView(spacer(12))
        codeRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER
        }
        idlePanel.addView(codeRow, LinearLayout.LayoutParams(WRAP, WRAP))

        idlePanel.addView(spacer(32))
        addressText = text("", 18f, color = MUTED).also { idlePanel.addView(it) }
        idlePanel.addView(spacer(12))
        statusText = text("", 18f, color = AMBER).also { idlePanel.addView(it) }

        // Bottom: small, focusable action (D-pad friendly).
        idlePanel.addView(View(this), LinearLayout.LayoutParams(1, 0, 1f))
        val forget = TextView(this).apply {
            text = "Forget paired phones"
            setTextColor(MUTED)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 16f)
            setPadding(dp(20), dp(10), dp(20), dp(10))
            isFocusable = true
            isClickable = true
            background = focusBackground()
            setOnFocusChangeListener { v, has -> (v as TextView).setTextColor(if (has) Color.WHITE else MUTED) }
            setOnClickListener {
                identity.forgetAllPhones()
                identity.newPairingCode()
                refreshIdleInfo()
                statusText.text = "Done. Phones must enter the new code next time."
            }
        }
        idlePanel.addView(forget, LinearLayout.LayoutParams(WRAP, WRAP).apply { gravity = Gravity.CENTER_HORIZONTAL })
        root.addView(idlePanel, FrameLayout.LayoutParams(MATCH, MATCH))

        // ---- Stats overlay (OK / Menu on the remote) ----
        overlay = text("", 16f, mono = true).apply {
            gravity = Gravity.START
            background = GradientDrawable().apply {
                setColor(0xD9121418.toInt())
                cornerRadius = dp(14).toFloat()
                setStroke(dp(1), LINE)
            }
            setPadding(dp(20), dp(14), dp(20), dp(14))
            visibility = View.GONE
        }
        root.addView(overlay, FrameLayout.LayoutParams(WRAP, WRAP, Gravity.TOP or Gravity.START).apply {
            setMargins(dp(32), dp(24), 0, 0)
        })

        // ---- Notices ("Connected to …") ----
        noticeText = text("", 20f).apply {
            background = GradientDrawable().apply {
                setColor(0xE6121418.toInt())
                cornerRadius = dp(28).toFloat()
                setStroke(dp(1), LINE)
            }
            setPadding(dp(28), dp(14), dp(28), dp(14))
            visibility = View.GONE
        }
        root.addView(noticeText, FrameLayout.LayoutParams(WRAP, WRAP, Gravity.BOTTOM or Gravity.CENTER_HORIZONTAL).apply {
            setMargins(dp(48), 0, dp(48), dp(40))
        })

        setContentView(root)
        root.addOnLayoutChangeListener { _, _, _, _, _, _, _, _, _ -> layoutSurface() }
        refreshIdleInfo()
    }

    // Rounded background that turns brand-red when focused with the remote
    private fun focusBackground() = StateListDrawable().apply {
        addState(intArrayOf(android.R.attr.state_focused), GradientDrawable().apply {
            setColor(RED)
            cornerRadius = dp(24).toFloat()
        })
        addState(intArrayOf(), GradientDrawable().apply {
            setColor(Color.TRANSPARENT)
            cornerRadius = dp(24).toFloat()
            setStroke(dp(1), LINE)
        })
    }

    private fun refreshIdleInfo() {
        nameText.text = identity.name
        val port = server?.port?.takeIf { it > 0 } ?: Protocol.DEFAULT_PORT
        val ips = ReceiverServer.localIpv4Addresses()
        val suffix = if (port != Protocol.DEFAULT_PORT) ":$port" else ""
        addressText.text = if (ips.isEmpty()) {
            "This TV isn't connected to a network"
        } else {
            "Phone can't find this TV?  Tap \"Enter the TV's address\" and type  " + ips.joinToString("  or  ") { "$it$suffix" }
        }
        // One rounded box per digit.
        codeRow.removeAllViews()
        identity.pairingCode.forEachIndexed { i, ch ->
            val box = text(ch.toString(), 48f, bold = true, mono = true).apply {
                gravity = Gravity.CENTER
                background = GradientDrawable().apply {
                    setColor(INK_RAISED)
                    cornerRadius = dp(16).toFloat()
                    setStroke(dp(2), LINE)
                }
            }
            codeRow.addView(box, LinearLayout.LayoutParams(dp(76), dp(92)).apply { if (i > 0) leftMargin = dp(14) })
        }
    }

    private fun showIdle(reason: String?) {
        streaming = false
        window.clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        overlay.visibility = View.GONE
        hideNotice()
        idlePanel.visibility = View.VISIBLE
        statusText.text = reason ?: ""
        videoW = 0
        videoH = 0
        layoutSurface()
        refreshIdleInfo()
        idlePanel.requestFocus()
    }

    // Sizes the SurfaceView to the video's aspect (fills the screen when within 1.5%)
    private fun layoutSurface() {
        val rw = root.width
        val rh = root.height
        if (rw == 0 || rh == 0) return
        var w = rw
        var h = rh
        if (videoW > 0 && videoH > 0) {
            val videoAspect = videoW.toFloat() / videoH
            val screenAspect = rw.toFloat() / rh
            if (abs(videoAspect - screenAspect) / screenAspect > 0.015f) {
                if (videoAspect > screenAspect) h = (rw / videoAspect).roundToInt() else w = (rh * videoAspect).roundToInt()
            }
        }
        val lp = surfaceView.layoutParams as FrameLayout.LayoutParams
        if (lp.width != w || lp.height != h) {
            lp.width = w
            lp.height = h
            lp.gravity = Gravity.CENTER
            surfaceView.layoutParams = lp
        }
    }

    private fun updateOverlay(s: ReceiverStats) {
        overlay.text = buildString {
            append("${s.width}×${s.height}  ${"%.1f".format(s.renderFps)} fps  ${"%.1f".format(s.bitrateKbps / 1000f)} Mbps\n")
            append("Latency ≈ ${s.latencyEstimateMs} ms  (RTT ${s.rttMs} ms, decode ${"%.1f".format(s.avgDecodeMs)} ms)\n")
            append("Dropped ${s.dropped}  ·  audio ${if (s.audio) "on" else "off"}")
        }
    }

    private val hideNoticeRunnable = Runnable { hideNotice() }

    private fun showNotice(message: String, autoHideMs: Long) {
        main.removeCallbacks(hideNoticeRunnable)
        noticeText.text = message
        noticeText.visibility = View.VISIBLE
        if (autoHideMs > 0) main.postDelayed(hideNoticeRunnable, autoHideMs)
    }

    private fun hideNotice() {
        main.removeCallbacks(hideNoticeRunnable)
        noticeText.visibility = View.GONE
    }

    override fun onKeyDown(keyCode: Int, event: KeyEvent): Boolean {
        if (streaming) {
            when (keyCode) {
                KeyEvent.KEYCODE_DPAD_CENTER, KeyEvent.KEYCODE_ENTER, KeyEvent.KEYCODE_NUMPAD_ENTER,
                KeyEvent.KEYCODE_MENU, KeyEvent.KEYCODE_INFO, KeyEvent.KEYCODE_BUTTON_A -> {
                    overlay.visibility = if (overlay.visibility == View.VISIBLE) View.GONE else View.VISIBLE
                    return true
                }
                KeyEvent.KEYCODE_BACK -> {
                    // Back twice to stop, so a stray press on the remote doesn't end the cast.
                    val now = android.os.SystemClock.uptimeMillis()
                    if (now - lastBackMs < BACK_CONFIRM_MS) {
                        lastBackMs = 0L
                        hideNotice()
                        server?.current?.let { s -> io.execute { s.stop("Stopped on the TV.") } }
                    } else {
                        lastBackMs = now
                        showNotice("Press Back again to stop casting", autoHideMs = BACK_CONFIRM_MS)
                    }
                    return true
                }
            }
        }
        return super.onKeyDown(keyCode, event)
    }

    // ---- Small view helpers ---------------------------------------------------------------

    private fun text(value: String, sizeSp: Float, bold: Boolean = false, mono: Boolean = false, color: Int = Color.WHITE) =
        TextView(this).apply {
            text = value
            setTextColor(color)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, sizeSp)
            gravity = Gravity.CENTER
            typeface = when {
                mono && bold -> Typeface.create(Typeface.MONOSPACE, Typeface.BOLD)
                mono -> Typeface.MONOSPACE
                bold -> Typeface.DEFAULT_BOLD
                else -> Typeface.DEFAULT
            }
        }

    private fun spacer(heightDp: Int) = View(this).apply {
        layoutParams = LinearLayout.LayoutParams(1, dp(heightDp))
    }

    private fun dp(v: Int) = (v * resources.displayMetrics.density).roundToInt()

    companion object {
        private const val TAG = "UI"
        private const val MATCH = ViewGroup.LayoutParams.MATCH_PARENT
        private const val BACK_CONFIRM_MS = 2_500L

        // fitcast brand colours (from the logo).
        private val RED = 0xFFD7262E.toInt()
        private val INK = 0xFF1E2127.toInt()
        private val INK_DARK = 0xFF121418.toInt()
        private val INK_RAISED = 0xFF23272E.toInt()
        private val LINE = 0xFF353A42.toInt()
        private val MUTED = 0xFFA3A8B1.toInt()
        private val AMBER = 0xFFFFC46B.toInt()
        private const val WRAP = ViewGroup.LayoutParams.WRAP_CONTENT
    }
}
