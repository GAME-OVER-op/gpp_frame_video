package com.gppfrc.video.gl

import android.opengl.GLES30

/**
 * Ping-pong pair of RGBA8 2D textures holding the previous and current real
 * frames, plus a single FBO used to render the decoder frame into whichever
 * texture is "current" this iteration.
 */
class FrameHistory(private val width: Int, private val height: Int) {

    private val tex = intArrayOf(
        GlUtil.createTexture2D(width, height),
        GlUtil.createTexture2D(width, height),
    )
    private val fbo: Int
    private var cur = 1 // first pushNew() flips to 0

    init {
        val fbos = IntArray(1)
        GLES30.glGenFramebuffers(1, fbos, 0)
        fbo = fbos[0]
    }

    /** Advances the ping-pong and returns the texture id to render the new frame into. */
    fun pushNew(): Int {
        cur = 1 - cur
        return tex[cur]
    }

    fun current(): Int = tex[cur]
    fun previous(): Int = tex[1 - cur]

    /** Binds the internal FBO with the given texture as color attachment 0. */
    fun bindFboFor(textureId: Int) {
        GLES30.glBindFramebuffer(GLES30.GL_FRAMEBUFFER, fbo)
        GLES30.glFramebufferTexture2D(
            GLES30.GL_FRAMEBUFFER, GLES30.GL_COLOR_ATTACHMENT0,
            GLES30.GL_TEXTURE_2D, textureId, 0
        )
        val status = GLES30.glCheckFramebufferStatus(GLES30.GL_FRAMEBUFFER)
        check(status == GLES30.GL_FRAMEBUFFER_COMPLETE) { "incomplete FBO: 0x${Integer.toHexString(status)}" }
        GLES30.glViewport(0, 0, width, height)
    }

    fun bindDefaultFramebuffer() {
        GLES30.glBindFramebuffer(GLES30.GL_FRAMEBUFFER, 0)
        GLES30.glViewport(0, 0, width, height)
    }

    fun release() {
        GLES30.glDeleteFramebuffers(1, intArrayOf(fbo), 0)
        GLES30.glDeleteTextures(2, tex, 0)
    }
}
