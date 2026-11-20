package com.fitcast.sender.video.gl

import android.opengl.EGL14
import android.opengl.EGLConfig
import android.opengl.EGLContext
import android.opengl.EGLDisplay
import android.opengl.EGLExt
import android.opengl.EGLSurface
import android.view.Surface

// Minimal EGL wrapper (after Grafika's EglCore)
class EglCore {
    val display: EGLDisplay
    val context: EGLContext
    private val config: EGLConfig

    // True if the config can create pbuffer surfaces; otherwise we rely on surfaceless contexts
    val supportsPbuffer: Boolean

    init {
        display = EGL14.eglGetDisplay(EGL14.EGL_DEFAULT_DISPLAY)
        check(display != EGL14.EGL_NO_DISPLAY) { "eglGetDisplay failed" }
        val version = IntArray(2)
        check(EGL14.eglInitialize(display, version, 0, version, 1)) { "eglInitialize failed" }

        val withPbuffer = chooseConfig(EGL14.EGL_WINDOW_BIT or EGL14.EGL_PBUFFER_BIT)
        supportsPbuffer = withPbuffer != null
        config = withPbuffer ?: chooseConfig(EGL14.EGL_WINDOW_BIT)
            ?: error("No recordable RGBA8888 EGL config on this device")

        val ctxAttribs = intArrayOf(EGL14.EGL_CONTEXT_CLIENT_VERSION, 2, EGL14.EGL_NONE)
        context = EGL14.eglCreateContext(display, config, EGL14.EGL_NO_CONTEXT, ctxAttribs, 0)
        checkEgl("eglCreateContext")
        check(context != EGL14.EGL_NO_CONTEXT) { "eglCreateContext returned no context" }
    }

    private fun chooseConfig(surfaceType: Int): EGLConfig? {
        val attribs = intArrayOf(
            EGL14.EGL_RED_SIZE, 8,
            EGL14.EGL_GREEN_SIZE, 8,
            EGL14.EGL_BLUE_SIZE, 8,
            EGL14.EGL_ALPHA_SIZE, 8,
            EGL14.EGL_RENDERABLE_TYPE, EGL14.EGL_OPENGL_ES2_BIT,
            EGL14.EGL_SURFACE_TYPE, surfaceType,
            EGL_RECORDABLE_ANDROID, 1,
            EGL14.EGL_NONE,
        )
        val configs = arrayOfNulls<EGLConfig>(1)
        val num = IntArray(1)
        val ok = EGL14.eglChooseConfig(display, attribs, 0, configs, 0, 1, num, 0)
        return if (ok && num[0] > 0) configs[0] else null
    }

    fun createWindowSurface(surface: Surface): EGLSurface {
        val s = EGL14.eglCreateWindowSurface(display, config, surface, intArrayOf(EGL14.EGL_NONE), 0)
        checkEgl("eglCreateWindowSurface")
        check(s != EGL14.EGL_NO_SURFACE) { "eglCreateWindowSurface returned no surface" }
        return s
    }

    // A 1x1 offscreen surface, or EGL_NO_SURFACE if pbuffers aren't supported (surfaceless)
    fun createOffscreenSurface(): EGLSurface {
        if (!supportsPbuffer) return EGL14.EGL_NO_SURFACE
        val attribs = intArrayOf(EGL14.EGL_WIDTH, 1, EGL14.EGL_HEIGHT, 1, EGL14.EGL_NONE)
        val s = EGL14.eglCreatePbufferSurface(display, config, attribs, 0)
        checkEgl("eglCreatePbufferSurface")
        return s
    }

    fun makeCurrent(surface: EGLSurface) {
        if (!EGL14.eglMakeCurrent(display, surface, surface, context)) {
            throw IllegalStateException("eglMakeCurrent failed: 0x${Integer.toHexString(EGL14.eglGetError())}")
        }
    }

    fun swapBuffers(surface: EGLSurface): Boolean = EGL14.eglSwapBuffers(display, surface)

    // Stamps the next frame on [surface]; the encoder copies this into BufferInfo.presentationTimeUs
    fun setPresentationTime(surface: EGLSurface, nanos: Long) {
        EGLExt.eglPresentationTimeANDROID(display, surface, nanos)
    }

    fun releaseSurface(surface: EGLSurface) {
        if (surface != EGL14.EGL_NO_SURFACE) EGL14.eglDestroySurface(display, surface)
    }

    fun release() {
        EGL14.eglMakeCurrent(display, EGL14.EGL_NO_SURFACE, EGL14.EGL_NO_SURFACE, EGL14.EGL_NO_CONTEXT)
        EGL14.eglDestroyContext(display, context)
        EGL14.eglReleaseThread()
        EGL14.eglTerminate(display)
    }

    private fun checkEgl(op: String) {
        val err = EGL14.eglGetError()
        if (err != EGL14.EGL_SUCCESS) throw IllegalStateException("$op: EGL error 0x${Integer.toHexString(err)}")
    }

    companion object {
        // EGLExt.EGL_RECORDABLE_ANDROID (constant only exposed from API 26)
        private const val EGL_RECORDABLE_ANDROID = 0x3142
    }
}
