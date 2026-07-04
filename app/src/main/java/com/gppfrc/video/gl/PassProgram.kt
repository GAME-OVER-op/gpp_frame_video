package com.gppfrc.video.gl

import android.opengl.GLES30

/**
 * Draws a plain RGBA8 2D texture full-screen. Used to emit the untouched real
 * frames into the encoder surface. This mirrors the module's
 * fgRenderCurrentGles(), which draws the current frame verbatim.
 */
class PassProgram {

    private val vertex = """#version 300 es
        in vec2 aPosition;
        in vec2 aTexCoord;
        out vec2 vTexCoord;
        void main() {
            gl_Position = vec4(aPosition, 0.0, 1.0);
            vTexCoord = aTexCoord;
        }
    """.trimIndent()

    private val fragment = """#version 300 es
        precision mediump float;
        uniform sampler2D sTexture;
        in vec2 vTexCoord;
        out vec4 outColor;
        void main() {
            outColor = texture(sTexture, vTexCoord);
        }
    """.trimIndent()

    private val program = GlUtil.createProgram(vertex, fragment)
    private val aPosition = GLES30.glGetAttribLocation(program, "aPosition")
    private val aTexCoord = GLES30.glGetAttribLocation(program, "aTexCoord")
    private val uTexture = GLES30.glGetUniformLocation(program, "sTexture")
    private val quad = GlUtil.createFloatBuffer(GlUtil.FULLSCREEN_QUAD)

    fun draw(textureId: Int) {
        GLES30.glUseProgram(program)

        quad.position(0)
        GLES30.glVertexAttribPointer(aPosition, 2, GLES30.GL_FLOAT, false, 16, quad)
        GLES30.glEnableVertexAttribArray(aPosition)
        quad.position(2)
        GLES30.glVertexAttribPointer(aTexCoord, 2, GLES30.GL_FLOAT, false, 16, quad)
        GLES30.glEnableVertexAttribArray(aTexCoord)

        GLES30.glActiveTexture(GLES30.GL_TEXTURE0)
        GLES30.glBindTexture(GLES30.GL_TEXTURE_2D, textureId)
        GLES30.glUniform1i(uTexture, 0)

        GLES30.glDrawArrays(GLES30.GL_TRIANGLE_STRIP, 0, 4)

        GLES30.glDisableVertexAttribArray(aPosition)
        GLES30.glDisableVertexAttribArray(aTexCoord)
        GLES30.glBindTexture(GLES30.GL_TEXTURE_2D, 0)
    }
}
