package com.gppfrc.video

import android.opengl.EGL14
import android.opengl.EGLConfig
import android.opengl.GLES30
import androidx.test.ext.junit.runners.AndroidJUnit4
import com.gppfrc.video.gl.BlendProgram
import com.gppfrc.video.gl.FrameHistory
import com.gppfrc.video.gl.GlUtil
import com.gppfrc.video.gl.MotionField
import org.junit.Assert.assertEquals
import org.junit.Test
import org.junit.runner.RunWith
import java.nio.ByteBuffer

@RunWith(AndroidJUnit4::class)
class MotionFieldTest {
    @Test fun movesPixelsInsteadOfMixingTheOriginalPositions() = withPbuffer {
        val history = FrameHistory(SIZE, SIZE)
        val motion = MotionField(SIZE, SIZE)
        val output = GlUtil.createTexture2D(SIZE, SIZE)
        try {
            upload(history.current(), shift = 0)
            upload(history.candidate(), shift = 5)
            val field = motion.estimate(history.current(), history.candidate())
            assertEquals(listOf(133, 128, 123, 128), pixel(2, 2)) // forward +5, backward -5

            history.bindFboFor(output)
            BlendProgram().draw(history.current(), history.candidate(), field, .4f, .055f, .18f, .85f, 1)
            GlUtil.checkGlError("render compensated frame")
            // At t=.4, the pattern has moved exactly two pixels, not faded in the same position.
            for (x in 44..52) {
                val want = color(x - 2, 48)
                assertEquals("Warped pixel at x=$x", want.toDouble(), pixel(x, 48).first().toDouble(), 1.0)
            }
        } finally {
            GLES30.glDeleteTextures(1, intArrayOf(output), 0)
            motion.release()
            history.release()
        }
    }

    private fun upload(texture: Int, shift: Int) {
        val data = ByteBuffer.allocateDirect(SIZE * SIZE * 4)
        for (y in 0 until SIZE) {
            for (x in 0 until SIZE) {
                val c = color((x - shift).coerceAtLeast(0), y).toByte()
                data.put(c).put(c).put(c).put(255.toByte())
            }
        }
        data.flip()
        GLES30.glBindTexture(GLES30.GL_TEXTURE_2D, texture)
        GLES30.glTexSubImage2D(GLES30.GL_TEXTURE_2D, 0, 0, 0, SIZE, SIZE, GLES30.GL_RGBA, GLES30.GL_UNSIGNED_BYTE, data)
    }

    private fun color(x: Int, y: Int) = (((x xor (y * 11)) * 93) + x * y * 13 + x * x * 7) and 255

    private fun pixel(x: Int, y: Int): List<Int> {
        val data = ByteBuffer.allocateDirect(4)
        GLES30.glReadPixels(x, y, 1, 1, GLES30.GL_RGBA, GLES30.GL_UNSIGNED_BYTE, data)
        return List(4) { data.get(it).toInt() and 255 }
    }

    private inline fun withPbuffer(run: () -> Unit) {
        val display = EGL14.eglGetDisplay(EGL14.EGL_DEFAULT_DISPLAY)
        check(EGL14.eglInitialize(display, null, 0, null, 0))
        val configs = arrayOfNulls<EGLConfig>(1)
        val attrs = intArrayOf(
            EGL14.EGL_SURFACE_TYPE, EGL14.EGL_PBUFFER_BIT,
            EGL14.EGL_RENDERABLE_TYPE, 0x40, // EGL_OPENGL_ES3_BIT_KHR
            EGL14.EGL_RED_SIZE, 8, EGL14.EGL_GREEN_SIZE, 8, EGL14.EGL_BLUE_SIZE, 8,
            EGL14.EGL_NONE,
        )
        check(EGL14.eglChooseConfig(display, attrs, 0, configs, 0, 1, IntArray(1), 0))
        val config = checkNotNull(configs[0])
        val ctx = EGL14.eglCreateContext(display, config, EGL14.EGL_NO_CONTEXT, intArrayOf(EGL14.EGL_CONTEXT_CLIENT_VERSION, 3, EGL14.EGL_NONE), 0)
        val surface = EGL14.eglCreatePbufferSurface(display, config, intArrayOf(EGL14.EGL_WIDTH, 1, EGL14.EGL_HEIGHT, 1, EGL14.EGL_NONE), 0)
        try {
            check(EGL14.eglMakeCurrent(display, surface, surface, ctx))
            run()
        } finally {
            EGL14.eglMakeCurrent(display, EGL14.EGL_NO_SURFACE, EGL14.EGL_NO_SURFACE, EGL14.EGL_NO_CONTEXT)
            EGL14.eglDestroySurface(display, surface)
            EGL14.eglDestroyContext(display, ctx)
            EGL14.eglReleaseThread()
            EGL14.eglTerminate(display)
        }
    }

    private companion object {
        const val SIZE = 96
    }
}
