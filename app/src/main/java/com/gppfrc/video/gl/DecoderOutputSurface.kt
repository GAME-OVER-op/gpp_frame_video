package com.gppfrc.video.gl

import android.graphics.SurfaceTexture
import android.opengl.GLES11Ext
import android.opengl.GLES30
import android.os.Handler
import android.os.HandlerThread
import android.os.SystemClock
import android.view.Surface

/**
 * Provides a [Surface] that the video decoder renders into. Internally the
 * surface is backed by a [SurfaceTexture] bound to an external OES texture, so
 * each decoded frame becomes a GL texture we can process.
 *
 * The frame-available callback is delivered on a dedicated Looper thread, which
 * is required because our processing runs on a background thread without its own
 * Looper (based on the Android CTS OutputSurface pattern).
 */
class DecoderOutputSurface {

    val textureId: Int
    private val surfaceTexture: SurfaceTexture
    val surface: Surface

    private val frameSyncObject = Object()
    private var frameAvailable = false
    private val stMatrix = FloatArray(16)

    private val callbackThread: HandlerThread

    init {
        val textures = IntArray(1)
        GLES30.glGenTextures(1, textures, 0)
        textureId = textures[0]
        GLES30.glBindTexture(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, textureId)
        GLES30.glTexParameteri(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, GLES30.GL_TEXTURE_MIN_FILTER, GLES30.GL_LINEAR)
        GLES30.glTexParameteri(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, GLES30.GL_TEXTURE_MAG_FILTER, GLES30.GL_LINEAR)
        GLES30.glTexParameteri(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, GLES30.GL_TEXTURE_WRAP_S, GLES30.GL_CLAMP_TO_EDGE)
        GLES30.glTexParameteri(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, GLES30.GL_TEXTURE_WRAP_T, GLES30.GL_CLAMP_TO_EDGE)

        surfaceTexture = SurfaceTexture(textureId)
        callbackThread = HandlerThread("frame-available").apply { start() }
        try {
            surfaceTexture.setOnFrameAvailableListener({
                synchronized(frameSyncObject) {
                    frameAvailable = true
                    frameSyncObject.notifyAll()
                }
            }, Handler(callbackThread.looper))
            surface = Surface(surfaceTexture)
        } catch (error: Throwable) {
            surfaceTexture.release()
            callbackThread.quitSafely()
            throw error
        }
    }

    /** Blocks until a new frame is available, then latches it into the texture. */
    fun awaitNewImage(checkActive: () -> Unit) {
        synchronized(frameSyncObject) {
            val deadline = SystemClock.elapsedRealtime() + 15_000L
            while (!frameAvailable) {
                checkActive()
                val remaining = deadline - SystemClock.elapsedRealtime()
                if (remaining <= 0) error("frame wait timed out")
                frameSyncObject.wait(minOf(remaining, 100L))
            }
            frameAvailable = false
        }
        surfaceTexture.updateTexImage()
        surfaceTexture.getTransformMatrix(stMatrix)
    }

    fun getTransformMatrix(): FloatArray = stMatrix

    fun release() {
        surfaceTexture.setOnFrameAvailableListener(null)
        surface.release()
        surfaceTexture.release()
        callbackThread.quitSafely()
    }
}
