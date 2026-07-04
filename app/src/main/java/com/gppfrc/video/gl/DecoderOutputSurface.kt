package com.gppfrc.video.gl

import android.graphics.SurfaceTexture
import android.opengl.GLES11Ext
import android.opengl.GLES30
import android.os.Handler
import android.os.HandlerThread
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

    private val callbackThread = HandlerThread("frame-available").apply { start() }
    private val callbackHandler = Handler(callbackThread.looper)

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
        surfaceTexture.setOnFrameAvailableListener({
            synchronized(frameSyncObject) {
                frameAvailable = true
                frameSyncObject.notifyAll()
            }
        }, callbackHandler)
        surface = Surface(surfaceTexture)
    }

    /** Blocks until a new frame is available, then latches it into the texture. */
    fun awaitNewImage(timeoutMs: Long = 5000L) {
        synchronized(frameSyncObject) {
            val deadline = System.currentTimeMillis() + timeoutMs
            while (!frameAvailable) {
                val remaining = deadline - System.currentTimeMillis()
                if (remaining <= 0) error("frame wait timed out")
                frameSyncObject.wait(remaining)
            }
            frameAvailable = false
        }
        surfaceTexture.updateTexImage()
        surfaceTexture.getTransformMatrix(stMatrix)
    }

    fun getTransformMatrix(): FloatArray = stMatrix

    fun release() {
        surface.release()
        surfaceTexture.release()
        callbackThread.quitSafely()
    }
}
