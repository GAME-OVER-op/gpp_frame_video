package com.gppfrc.video.gl

import android.opengl.GLES11Ext
import android.opengl.GLES30

/**
 * Copies a decoder output frame (an external OES texture fed by a
 * SurfaceTexture) into a normal RGBA8 2D texture, applying the SurfaceTexture
 * transform matrix. We need the frame in a plain 2D texture so the blend shader
 * can read it via texelFetch across two consecutive frames.
 */
class OesCopyProgram {

    private val vertex = """#version 300 es
        in vec2 aPosition;
        in vec2 aTexCoord;
        uniform mat4 uStMatrix;
        out vec2 vTexCoord;
        void main() {
            gl_Position = vec4(aPosition, 0.0, 1.0);
            vTexCoord = (uStMatrix * vec4(aTexCoord, 0.0, 1.0)).xy;
        }
    """.trimIndent()

    private val fragment = """#version 300 es
        #extension GL_OES_EGL_image_external_essl3 : require
        precision mediump float;
        uniform samplerExternalOES sTexture;
        in vec2 vTexCoord;
        out vec4 outColor;
        void main() {
            outColor = texture(sTexture, vTexCoord);
        }
    """.trimIndent()

    private val program = GlUtil.createProgram(vertex, fragment)
    private val aPosition = GLES30.glGetAttribLocation(program, "aPosition")
    private val aTexCoord = GLES30.glGetAttribLocation(program, "aTexCoord")
    private val uStMatrix = GLES30.glGetUniformLocation(program, "uStMatrix")
    private val uTexture = GLES30.glGetUniformLocation(program, "sTexture")
    private val quad = GlUtil.createFloatBuffer(GlUtil.FULLSCREEN_QUAD)

    fun draw(oesTextureId: Int, stMatrix: FloatArray) {
        GLES30.glUseProgram(program)

        quad.position(0)
        GLES30.glVertexAttribPointer(aPosition, 2, GLES30.GL_FLOAT, false, 16, quad)
        GLES30.glEnableVertexAttribArray(aPosition)
        quad.position(2)
        GLES30.glVertexAttribPointer(aTexCoord, 2, GLES30.GL_FLOAT, false, 16, quad)
        GLES30.glEnableVertexAttribArray(aTexCoord)

        GLES30.glUniformMatrix4fv(uStMatrix, 1, false, stMatrix, 0)

        GLES30.glActiveTexture(GLES30.GL_TEXTURE0)
        GLES30.glBindTexture(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, oesTextureId)
        GLES30.glUniform1i(uTexture, 0)

        GLES30.glDrawArrays(GLES30.GL_TRIANGLE_STRIP, 0, 4)

        GLES30.glDisableVertexAttribArray(aPosition)
        GLES30.glDisableVertexAttribArray(aTexCoord)
        GLES30.glBindTexture(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, 0)
    }
}
