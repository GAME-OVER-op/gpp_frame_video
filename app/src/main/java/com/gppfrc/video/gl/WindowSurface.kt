package com.gppfrc.video.gl

import android.opengl.EGLSurface
import android.view.Surface

/**
 * Wraps a MediaCodec encoder input [Surface] as an EGL window surface we can
 * render into. Timestamps are pushed with [setPresentationTime] before each
 * [swapBuffers], matching the encoder's expectation of monotonically
 * increasing presentation times.
 */
class WindowSurface(
    private val eglCore: EglCore,
    surface: Surface,
) {
    private val eglSurface: EGLSurface = eglCore.createWindowSurface(surface)

    fun makeCurrent() = eglCore.makeCurrent(eglSurface)

    fun setPresentationTime(nsecs: Long) = eglCore.setPresentationTime(eglSurface, nsecs)

    fun swapBuffers() = check(eglCore.swapBuffers(eglSurface)) { "EGL buffer swap failed" }

    fun release() {
        eglCore.releaseSurface(eglSurface)
    }
}
