package com.gppfrc.video.gl

import android.opengl.GLES30

/** Render a two-frame analysis shader to a small RGBA8 texture. */
internal class FrameTexturePass(
    private val width: Int,
    private val height: Int,
    fragment: String,
    linear: Boolean = false,
) {
    val texture = GlUtil.createTexture2D(width, height)
    private val program = GlUtil.createProgram(VERTEX, fragment)
    private val aPosition = GLES30.glGetAttribLocation(program, "aPosition")
    private val uFirst = GLES30.glGetUniformLocation(program, "uFirst")
    private val uSecond = GLES30.glGetUniformLocation(program, "uSecond")
    private val quad = GlUtil.createFloatBuffer(GlUtil.FULLSCREEN_QUAD)
    private val fbo: Int

    init {
        if (linear) {
            GLES30.glBindTexture(GLES30.GL_TEXTURE_2D, texture)
            GLES30.glTexParameteri(GLES30.GL_TEXTURE_2D, GLES30.GL_TEXTURE_MIN_FILTER, GLES30.GL_LINEAR)
            GLES30.glTexParameteri(GLES30.GL_TEXTURE_2D, GLES30.GL_TEXTURE_MAG_FILTER, GLES30.GL_LINEAR)
            GLES30.glBindTexture(GLES30.GL_TEXTURE_2D, 0)
        }
        val framebuffers = IntArray(1)
        GLES30.glGenFramebuffers(1, framebuffers, 0)
        fbo = framebuffers[0]
        GLES30.glBindFramebuffer(GLES30.GL_FRAMEBUFFER, fbo)
        GLES30.glFramebufferTexture2D(GLES30.GL_FRAMEBUFFER, GLES30.GL_COLOR_ATTACHMENT0, GLES30.GL_TEXTURE_2D, texture, 0)
        check(GLES30.glCheckFramebufferStatus(GLES30.GL_FRAMEBUFFER) == GLES30.GL_FRAMEBUFFER_COMPLETE) {
            "analysis framebuffer is incomplete"
        }
        GLES30.glBindFramebuffer(GLES30.GL_FRAMEBUFFER, 0)
    }

    /** Leaves the analysis framebuffer bound for optional readback. */
    fun draw(first: Int, second: Int) {
        GLES30.glBindFramebuffer(GLES30.GL_FRAMEBUFFER, fbo)
        GLES30.glViewport(0, 0, width, height)
        GLES30.glUseProgram(program)
        GLES30.glVertexAttribPointer(aPosition, 2, GLES30.GL_FLOAT, false, 16, quad)
        GLES30.glEnableVertexAttribArray(aPosition)
        GLES30.glActiveTexture(GLES30.GL_TEXTURE1)
        GLES30.glBindTexture(GLES30.GL_TEXTURE_2D, second)
        GLES30.glUniform1i(uSecond, 1)
        GLES30.glActiveTexture(GLES30.GL_TEXTURE0)
        GLES30.glBindTexture(GLES30.GL_TEXTURE_2D, first)
        GLES30.glUniform1i(uFirst, 0)
        GLES30.glDrawArrays(GLES30.GL_TRIANGLE_STRIP, 0, 4)
        GLES30.glDisableVertexAttribArray(aPosition)
    }

    fun release() {
        GLES30.glDeleteFramebuffers(1, intArrayOf(fbo), 0)
        GLES30.glDeleteTextures(1, intArrayOf(texture), 0)
        GLES30.glDeleteProgram(program)
    }

    private companion object {
        const val VERTEX = """#version 300 es
            in vec2 aPosition;
            out vec2 uv;
            void main() {
                gl_Position = vec4(aPosition, 0.0, 1.0);
                uv = aPosition * 0.5 + 0.5;
            }
        """
    }
}
