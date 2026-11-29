package com.gppfrc.video.gl

import android.opengl.GLES30
import com.gppfrc.video.FrameChange
import java.nio.ByteBuffer

/** Compares decoded pictures tile by tile; only a few KiB of summary leave the GPU. */
internal class FrameAnalysis(width: Int, height: Int) {
    private val cols = ((width + 15) / 16).coerceIn(4, 40)
    private val rows = ((height + 15) / 16).coerceIn(4, 40)
    private val pass = FrameTexturePass(cols, rows, """#version 300 es
        precision highp float;
        precision highp sampler2D;
        uniform sampler2D uFirst;
        uniform sampler2D uSecond;
        out vec4 stats;

        void main() {
            ivec2 size = textureSize(uFirst, 0);
            ivec2 base = ivec2(gl_FragCoord.xy) * 8;
            float sum = 0.0, changed = 0.0, strong = 0.0;
            for (int y = 0; y < 8; y++) {
                for (int x = 0; x < 8; x++) {
                    vec2 p = (vec2(base + ivec2(x, y)) + 0.5) / vec2(${cols * 8}.0, ${rows * 8}.0);
                    ivec2 at = min(ivec2(p * vec2(size)), size - 1);
                    vec3 diff = abs(texelFetch(uFirst, at, 0).rgb - texelFetch(uSecond, at, 0).rgb);
                    float d = max(dot(diff, vec3(0.299, 0.587, 0.114)), 0.65 * max(max(diff.r, diff.g), diff.b));
                    sum += d;
                    changed += step(0.055, d);
                    strong += step(0.18, d);
                }
            }
            stats = vec4(vec3(sum, changed, strong) / 64.0, 1.0);
        }
    """)
    private val stats = ByteBuffer.allocateDirect(cols * rows * 4)

    fun compare(anchor: Int, candidate: Int): FrameChange {
        pass.draw(anchor, candidate)
        stats.clear()
        GLES30.glReadPixels(0, 0, cols, rows, GLES30.GL_RGBA, GLES30.GL_UNSIGNED_BYTE, stats)
        var sum = 0
        var hasLocalChange = false
        var mostlyDifferent = 0
        val count = cols * rows
        for (i in 0 until count) {
            val mean = stats.get(i * 4).toInt() and 255
            val changed = stats.get(i * 4 + 1).toInt() and 255
            val strong = stats.get(i * 4 + 2).toInt() and 255
            sum += mean
            // As few as three strongly changed points in one tile can be a moving detail.
            hasLocalChange = hasLocalChange || strong >= 12 || (changed >= 24 && mean >= 4)
            if (mean >= 32 && strong >= 90) mostlyDifferent++
        }
        return when {
            mostlyDifferent * 5 >= count * 4 && sum >= 45 * count -> FrameChange.Cut
            !hasLocalChange && sum <= 3 * count -> FrameChange.Duplicate
            else -> FrameChange.Motion
        }
    }

    fun release() = pass.release()
}
