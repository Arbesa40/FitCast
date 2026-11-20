package com.fitcast.sender.video.gl

import android.graphics.SurfaceTexture
import android.opengl.EGL14
import android.opengl.EGLSurface
import android.opengl.GLES11Ext
import android.opengl.GLES20
import android.os.Handler
import android.os.HandlerThread
import android.os.SystemClock
import android.view.Surface
import com.fitcast.sender.util.FcLog
import com.fitcast.sender.video.VideoCropStabilizer
import com.fitcast.sender.video.VideoRegionDetector
import com.fitcast.sender.video.CropAnimator
import com.fitcast.sender.video.CropMath
import com.fitcast.sender.video.CropMode
import com.fitcast.sender.video.NormRect
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.FloatBuffer
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import kotlin.math.max
import kotlin.math.roundToInt

// The crop pipeline
class GlCropRenderer(private val listener: Listener) {

    interface Listener {
        // The crop actually being drawn changed (for the UI)
        fun onCropChanged(effectiveMode: CropMode, rect: NormRect) {}

        // A frame was submitted to the encoder
        fun onFrameDrawn() {}
    }

    private val thread = HandlerThread("FitCast-GL").apply { start() }
    private val handler = Handler(thread.looper)

    // ---- GL-thread state ----------------------------------------------------------------
    private lateinit var egl: EglCore
    private var offscreen: EGLSurface = EGL14.EGL_NO_SURFACE
    private var window: EGLSurface = EGL14.EGL_NO_SURFACE
    private var surfaceTexture: SurfaceTexture? = null
    private var inputSurface: Surface? = null
    private var oesTexture = 0
    private var program = 0
    private var aPosition = 0
    private var aTexCoord = 0
    private var uTexMatrix = 0
    private var uCrop = 0
    private val texMatrix = FloatArray(16)

    private var captureW = 0
    private var captureH = 0
    private var outW = 0
    private var outH = 0
    private var minFrameIntervalNs = 0L
    private var lastDrawNs = 0L
    private var hasFrame = false
    private var redrawPosted = false

    private var cropMode = CropMode.NONE
    private var receiverAspect = 16f / 9f
    private var safeRegion = NormRect.FULL
    private val animator = CropAnimator()
    private val detector = VideoRegionDetector()
    private val stabilizer = VideoCropStabilizer()
    private var lastMotionMs = 0L
    private var notVideoSinceMs = 0L
    private var lastReportedRect: NormRect? = null
    private var lastReportedMode: CropMode? = null

    // Detection framebuffer
    private var fbo = 0
    private var fboTexture = 0
    private var gridW = 0
    private var gridH = 0
    private var readBuffer: ByteBuffer? = null
    private var readBytes = ByteArray(0)
    private var lastDetectMs = 0L

    private val quad: FloatBuffer = floatBuffer(
        // x, y, u, v  (triangle strip)
        -1f, -1f, 0f, 0f,
        1f, -1f, 1f, 0f,
        -1f, 1f, 0f, 1f,
        1f, 1f, 1f, 1f,
    )

    // Sets up EGL and the capture SurfaceTexture
    fun start(captureWidth: Int, captureHeight: Int): Surface {
        var result: Surface? = null
        var failure: Throwable? = null
        runBlocking {
            try {
                egl = EglCore()
                offscreen = egl.createOffscreenSurface()
                egl.makeCurrent(offscreen)
                setupGl()
                captureW = captureWidth
                captureH = captureHeight
                val st = SurfaceTexture(oesTexture)
                st.setDefaultBufferSize(captureW, captureH)
                st.setOnFrameAvailableListener({ onFrameAvailable() }, handler)
                surfaceTexture = st
                inputSurface = Surface(st)
                setupDetectionTarget()
                result = inputSurface
                FcLog.i(TAG, "GL ready: capture ${captureW}x$captureH, pbuffer=${egl.supportsPbuffer}, " +
                    "GL_RENDERER=${GLES20.glGetString(GLES20.GL_RENDERER)}")
            } catch (t: Throwable) {
                failure = t
            }
        }
        failure?.let { throw IllegalStateException("GL setup failed: ${it.message}", it) }
        return result ?: error("GL setup produced no surface")
    }

    // Points the renderer at a new encoder input surface ([surface] = null detaches)
    fun setOutput(surface: Surface?, width: Int, height: Int, fps: Int) {
        runBlocking {
            if (window != EGL14.EGL_NO_SURFACE) {
                egl.makeCurrent(offscreen)
                egl.releaseSurface(window)
                window = EGL14.EGL_NO_SURFACE
            }
            if (surface != null) {
                window = egl.createWindowSurface(surface)
                outW = width
                outH = height
                // Allow slight jitter so a 60 Hz source isn't decimated to 30 fps.
                minFrameIntervalNs = if (fps > 0) (1_000_000_000L / fps) * 85 / 100 else 0L
                FcLog.i(TAG, "Output surface ${width}x$height @$fps")
                if (hasFrame) postRedraw(0)
            }
        }
    }

    // The phone rotated / unfolded: the VirtualDisplay was resized to [w] x [h]
    fun setCaptureSize(w: Int, h: Int) = handler.post {
        if (w == captureW && h == captureH) return@post
        captureW = w
        captureH = h
        surfaceTexture?.setDefaultBufferSize(w, h)
        setupDetectionTarget()
        stabilizer.reset()
        detector.reset()
        updateCropTarget(animate = false)
        FcLog.i(TAG, "Capture size now ${w}x$h")
    }

    fun setCropConfig(mode: CropMode, receiverAspect: Float, safeRegion: NormRect) = handler.post {
        cropMode = mode
        this.receiverAspect = receiverAspect
        this.safeRegion = safeRegion
        updateCropTarget(animate = true)
        lastDetectMs = 0L // run AUTO detection on the next frame
        if (hasFrame) postRedraw(0)
    }

    // Forgets the current video area and fits again from scratch ("Refit video")
    fun refit() = handler.post {
        stabilizer.reset()
        detector.reset()
        lastMotionMs = SystemClock.uptimeMillis()
        updateCropTarget(animate = true)
        FcLog.i(TAG, "Refit requested")
    }

    // Draws the last frame again (e.g. after a keyframe request on a static screen)
    fun requestRedraw() = handler.post { if (hasFrame) postRedraw(0) }

    fun release() {
        runBlocking {
            try {
                surfaceTexture?.setOnFrameAvailableListener(null)
                inputSurface?.release()
                surfaceTexture?.release()
                if (::egl.isInitialized) {
                    egl.makeCurrent(offscreen)
                    if (fbo != 0) GLES20.glDeleteFramebuffers(1, intArrayOf(fbo), 0)
                    if (fboTexture != 0) GLES20.glDeleteTextures(1, intArrayOf(fboTexture), 0)
                    if (oesTexture != 0) GLES20.glDeleteTextures(1, intArrayOf(oesTexture), 0)
                    if (program != 0) GLES20.glDeleteProgram(program)
                    egl.releaseSurface(window)
                    egl.releaseSurface(offscreen)
                    egl.release()
                }
            } catch (t: Throwable) {
                FcLog.w(TAG, "GL release error", t)
            }
        }
        thread.quitSafely()
    }

    // ---- GL thread internals ------------------------------------------------------------

    private fun onFrameAvailable() {
        val st = surfaceTexture ?: return
        try {
            st.updateTexImage()
        } catch (e: RuntimeException) {
            FcLog.w(TAG, "updateTexImage failed", e)
            return
        }
        hasFrame = true
        if (window == EGL14.EGL_NO_SURFACE) return
        val now = System.nanoTime()
        val wait = minFrameIntervalNs - (now - lastDrawNs)
        // Frame-rate cap: skip drawing now, but make sure the latest frame is drawn soon.
        if (wait > 0) postRedraw(wait / 1_000_000L + 1) else drawFrame()
    }

    private fun postRedraw(delayMs: Long) {
        if (redrawPosted) return
        redrawPosted = true
        handler.postDelayed({
            redrawPosted = false
            if (hasFrame && window != EGL14.EGL_NO_SURFACE) drawFrame()
        }, delayMs)
    }

    private fun drawFrame() {
        val st = surfaceTexture ?: return
        val nowMs = SystemClock.uptimeMillis()
        egl.makeCurrent(window)
        st.getTransformMatrix(texMatrix)

        // 1) Encoder frame: clear to black, then draw the cropped texture into a centred viewport.
        val crop = animator.value(nowMs)
        val contentAspect = crop.pixelAspect(captureW, captureH)
        val vp = CropMath.fitViewport(contentAspect, outW, outH)
        GLES20.glBindFramebuffer(GLES20.GL_FRAMEBUFFER, 0)
        GLES20.glViewport(0, 0, outW, outH)
        GLES20.glClearColor(0f, 0f, 0f, 1f)
        GLES20.glClear(GLES20.GL_COLOR_BUFFER_BIT)
        GLES20.glViewport(vp.x, vp.y, vp.width, vp.height)
        drawQuad(crop)
        val ptsNs = System.nanoTime()
        egl.setPresentationTime(window, ptsNs)
        if (!egl.swapBuffers(window)) {
            FcLog.w(TAG, "eglSwapBuffers failed: 0x${Integer.toHexString(EGL14.eglGetError())}")
        }
        lastDrawNs = ptsNs
        listener.onFrameDrawn()

        // 2) AUTO: sample a small copy of the screen a few times a second to find the moving video area.
        if (CropMath.effectiveMode(cropMode, captureW, captureH) == CropMode.AUTO &&
            nowMs - lastDetectMs >= DETECT_INTERVAL_MS
        ) {
            lastDetectMs = nowMs
            runDetection()
        }

        if (animator.isAnimating(nowMs)) postRedraw(16)
        reportCropIfChanged()
    }

    private fun drawQuad(crop: NormRect) {
        GLES20.glUseProgram(program)
        GLES20.glActiveTexture(GLES20.GL_TEXTURE0)
        GLES20.glBindTexture(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, oesTexture)
        GLES20.glUniformMatrix4fv(uTexMatrix, 1, false, texMatrix, 0)
        // Crop rect is top-left based; texture space has v = 0 at the bottom of the image.
        GLES20.glUniform4f(uCrop, crop.left, 1f - crop.bottom, crop.width, crop.height)
        quad.position(0)
        GLES20.glVertexAttribPointer(aPosition, 2, GLES20.GL_FLOAT, false, 16, quad)
        GLES20.glEnableVertexAttribArray(aPosition)
        quad.position(2)
        GLES20.glVertexAttribPointer(aTexCoord, 2, GLES20.GL_FLOAT, false, 16, quad)
        GLES20.glEnableVertexAttribArray(aTexCoord)
        GLES20.glDrawArrays(GLES20.GL_TRIANGLE_STRIP, 0, 4)
        GLES20.glDisableVertexAttribArray(aPosition)
        GLES20.glDisableVertexAttribArray(aTexCoord)
    }

    private fun runDetection() {
        if (fbo == 0 || gridW == 0 || gridH == 0) return
        val buf = readBuffer ?: return
        GLES20.glBindFramebuffer(GLES20.GL_FRAMEBUFFER, fbo)
        GLES20.glViewport(0, 0, gridW, gridH)
        GLES20.glClearColor(0f, 0f, 0f, 1f)
        GLES20.glClear(GLES20.GL_COLOR_BUFFER_BIT)
        drawQuad(NormRect.FULL)
        buf.position(0)
        GLES20.glReadPixels(0, 0, gridW, gridH, GLES20.GL_RGBA, GLES20.GL_UNSIGNED_BYTE, buf)
        GLES20.glBindFramebuffer(GLES20.GL_FRAMEBUFFER, 0)
        buf.position(0)
        buf.get(readBytes, 0, gridW * gridH * 4)

        val nowMs = SystemClock.uptimeMillis()
        when (val result = detector.feed(readBytes, gridW, gridH, bottomUp = true, searchRegion = safeRegion)) {
            is VideoRegionDetector.Result.Region -> {
                lastMotionMs = nowMs
                notVideoSinceMs = 0L
                val applied = stabilizer.feed(result.rect, nowMs) { strip -> detector.isBar(strip) }
                if (applied != null) {
                    FcLog.i(TAG, "Video area: $applied")
                    updateCropTarget(animate = true)
                }
            }
            VideoRegionDetector.Result.NotVideo -> {
                // Something moves that isn't a video (spinner, scrolling feed, animated ad)
                if (notVideoSinceMs == 0L) notVideoSinceMs = nowMs
                val portrait = captureH > captureW
                if (portrait && stabilizer.applied != null && nowMs - notVideoSinceMs > NOT_VIDEO_RESET_MS) {
                    FcLog.i(TAG, "No video on screen any more: showing the full screen")
                    stabilizer.reset()
                    updateCropTarget(animate = true)
                }
            }
            VideoRegionDetector.Result.NoMotion -> {
                notVideoSinceMs = 0L
                // A paused video keeps its crop; after 30 s with nothing moving (user left the video) show the full screen.
                if (stabilizer.applied != null && nowMs - lastMotionMs > NO_MOTION_RESET_MS) {
                    FcLog.i(TAG, "No video motion for ${NO_MOTION_RESET_MS / 1000} s: showing the full screen")
                    stabilizer.reset()
                    updateCropTarget(animate = true)
                }
            }
            VideoRegionDetector.Result.NotReady -> Unit
        }
    }

    private fun updateCropTarget(animate: Boolean) {
        val target = CropMath.cropFor(cropMode, captureW, captureH, receiverAspect, stabilizer.applied)
        animator.setTarget(target, SystemClock.uptimeMillis(), animate)
    }

    private fun reportCropIfChanged() {
        val mode = CropMath.effectiveMode(cropMode, captureW, captureH)
        val target = animator.target
        if (mode != lastReportedMode || target != lastReportedRect) {
            lastReportedMode = mode
            lastReportedRect = target
            listener.onCropChanged(mode, target)
        }
    }

    private fun setupGl() {
        val tex = IntArray(1)
        GLES20.glGenTextures(1, tex, 0)
        oesTexture = tex[0]
        GLES20.glBindTexture(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, oesTexture)
        GLES20.glTexParameteri(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, GLES20.GL_TEXTURE_MIN_FILTER, GLES20.GL_LINEAR)
        GLES20.glTexParameteri(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, GLES20.GL_TEXTURE_MAG_FILTER, GLES20.GL_LINEAR)
        GLES20.glTexParameteri(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, GLES20.GL_TEXTURE_WRAP_S, GLES20.GL_CLAMP_TO_EDGE)
        GLES20.glTexParameteri(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, GLES20.GL_TEXTURE_WRAP_T, GLES20.GL_CLAMP_TO_EDGE)

        program = buildProgram(VERTEX_SHADER, FRAGMENT_SHADER)
        aPosition = GLES20.glGetAttribLocation(program, "aPosition")
        aTexCoord = GLES20.glGetAttribLocation(program, "aTexCoord")
        uTexMatrix = GLES20.glGetUniformLocation(program, "uTexMatrix")
        uCrop = GLES20.glGetUniformLocation(program, "uCrop")
    }

    // (Re)creates the small framebuffer used for AUTO detection, sized to the capture aspect
    private fun setupDetectionTarget() {
        if (captureW <= 0 || captureH <= 0) return
        val longSide = DETECT_LONG_SIDE
        if (captureW >= captureH) {
            gridW = longSide
            gridH = max(16, (longSide.toFloat() * captureH / captureW).roundToInt())
        } else {
            gridH = longSide
            gridW = max(16, (longSide.toFloat() * captureW / captureH).roundToInt())
        }
        if (fbo != 0) GLES20.glDeleteFramebuffers(1, intArrayOf(fbo), 0)
        if (fboTexture != 0) GLES20.glDeleteTextures(1, intArrayOf(fboTexture), 0)
        val ids = IntArray(1)
        GLES20.glGenTextures(1, ids, 0)
        fboTexture = ids[0]
        GLES20.glBindTexture(GLES20.GL_TEXTURE_2D, fboTexture)
        GLES20.glTexImage2D(GLES20.GL_TEXTURE_2D, 0, GLES20.GL_RGBA, gridW, gridH, 0, GLES20.GL_RGBA, GLES20.GL_UNSIGNED_BYTE, null)
        GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D, GLES20.GL_TEXTURE_MIN_FILTER, GLES20.GL_LINEAR)
        GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D, GLES20.GL_TEXTURE_MAG_FILTER, GLES20.GL_LINEAR)
        GLES20.glGenFramebuffers(1, ids, 0)
        fbo = ids[0]
        GLES20.glBindFramebuffer(GLES20.GL_FRAMEBUFFER, fbo)
        GLES20.glFramebufferTexture2D(GLES20.GL_FRAMEBUFFER, GLES20.GL_COLOR_ATTACHMENT0, GLES20.GL_TEXTURE_2D, fboTexture, 0)
        val status = GLES20.glCheckFramebufferStatus(GLES20.GL_FRAMEBUFFER)
        GLES20.glBindFramebuffer(GLES20.GL_FRAMEBUFFER, 0)
        if (status != GLES20.GL_FRAMEBUFFER_COMPLETE) {
            FcLog.w(TAG, "Detection framebuffer incomplete (0x${Integer.toHexString(status)}); AUTO crop disabled")
            GLES20.glDeleteFramebuffers(1, intArrayOf(fbo), 0)
            fbo = 0
            return
        }
        readBuffer = ByteBuffer.allocateDirect(gridW * gridH * 4).order(ByteOrder.nativeOrder())
        readBytes = ByteArray(gridW * gridH * 4)
    }

    private fun runBlocking(block: () -> Unit) {
        if (Thread.currentThread() == thread) {
            block(); return
        }
        val latch = CountDownLatch(1)
        val posted = handler.post {
            try { block() } finally { latch.countDown() }
        }
        if (posted && !latch.await(5, TimeUnit.SECONDS)) FcLog.w(TAG, "GL thread did not respond in 5 s")
    }

    companion object {
        private const val TAG = "GL"
        private const val DETECT_INTERVAL_MS = 250L
        private const val DETECT_LONG_SIDE = 256
        private const val NO_MOTION_RESET_MS = 30_000L
        private const val NOT_VIDEO_RESET_MS = 4_000L

        private const val VERTEX_SHADER = """
            attribute vec4 aPosition;
            attribute vec2 aTexCoord;
            uniform mat4 uTexMatrix;
            uniform vec4 uCrop; // u0, v0, uScale, vScale
            varying vec2 vTexCoord;
            void main() {
                gl_Position = aPosition;
                vec2 t = uCrop.xy + aTexCoord * uCrop.zw;
                vTexCoord = (uTexMatrix * vec4(t, 0.0, 1.0)).xy;
            }
        """

        private const val FRAGMENT_SHADER = """
            #extension GL_OES_EGL_image_external : require
            precision mediump float;
            varying vec2 vTexCoord;
            uniform samplerExternalOES sTexture;
            void main() {
                gl_FragColor = texture2D(sTexture, vTexCoord);
            }
        """

        private fun floatBuffer(vararg values: Float): FloatBuffer =
            ByteBuffer.allocateDirect(values.size * 4).order(ByteOrder.nativeOrder()).asFloatBuffer().apply {
                put(values); position(0)
            }

        private fun compile(type: Int, source: String): Int {
            val shader = GLES20.glCreateShader(type)
            GLES20.glShaderSource(shader, source.trimIndent())
            GLES20.glCompileShader(shader)
            val ok = IntArray(1)
            GLES20.glGetShaderiv(shader, GLES20.GL_COMPILE_STATUS, ok, 0)
            if (ok[0] == 0) {
                val log = GLES20.glGetShaderInfoLog(shader)
                GLES20.glDeleteShader(shader)
                error("Shader compile failed: $log")
            }
            return shader
        }

        private fun buildProgram(vs: String, fs: String): Int {
            val v = compile(GLES20.GL_VERTEX_SHADER, vs)
            val f = compile(GLES20.GL_FRAGMENT_SHADER, fs)
            val p = GLES20.glCreateProgram()
            GLES20.glAttachShader(p, v)
            GLES20.glAttachShader(p, f)
            GLES20.glLinkProgram(p)
            val ok = IntArray(1)
            GLES20.glGetProgramiv(p, GLES20.GL_LINK_STATUS, ok, 0)
            GLES20.glDeleteShader(v)
            GLES20.glDeleteShader(f)
            if (ok[0] == 0) {
                val log = GLES20.glGetProgramInfoLog(p)
                GLES20.glDeleteProgram(p)
                error("Program link failed: $log")
            }
            return p
        }
    }
}
