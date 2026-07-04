package com.gppfrc.video.gl

import android.opengl.EGLDisplay
import android.opengl.EGLSurface

/**
 * Thin alias around [android.opengl.EGLExt] so the rest of the code reads
 * cleanly. Kept separate to avoid import clashes with our [EglCore].
 */
object EGLExt {
    fun setPresentationTime(display: EGLDisplay, surface: EGLSurface, nsecs: Long) {
        android.opengl.EGLExt.eglPresentationTimeANDROID(display, surface, nsecs)
    }
}
