package com.gppfrc.video.gl

/** Lightweight bidirectional block matching. Each tile stores two XY vectors in source pixels. */
internal class MotionField(width: Int, height: Int) {
    private val cols = ((width + 23) / 24).coerceIn(4, 48)
    private val rows = ((height + 23) / 24).coerceIn(4, 48)
    private val pass = FrameTexturePass(cols, rows, """#version 300 es
        precision highp float;
        precision highp sampler2D;
        uniform sampler2D uFirst;
        uniform sampler2D uSecond;
        in vec2 uv;
        out vec4 field;

        float matchCost(sampler2D source, sampler2D dest, ivec2 center, ivec2 offset, ivec2 spacing, ivec2 size) {
            float cost = 0.0;
            for (int y = -1; y <= 1; y++) {
                for (int x = -1; x <= 1; x++) {
                    ivec2 p = center + ivec2(x, y) * spacing;
                    ivec2 a = clamp(p, ivec2(0), size - 1);
                    ivec2 b = clamp(p + offset, ivec2(0), size - 1);
                    vec3 delta = abs(texelFetch(source, a, 0).rgb - texelFetch(dest, b, 0).rgb);
                    cost += max(dot(delta, vec3(0.299, 0.587, 0.114)), 0.55 * max(max(delta.r, delta.g), delta.b));
                }
            }
            return cost / 9.0;
        }

        vec2 searchVector(sampler2D source, sampler2D dest, ivec2 center, ivec2 size, int stepPx) {
            ivec2 spacing = max(ivec2(1), ivec2(0.36 * vec2(size) / vec2($cols.0, $rows.0) + 0.5));
            float still = matchCost(source, dest, center, ivec2(0), spacing, size);
            if (still < 0.024) return vec2(0.0);
            ivec2 best = ivec2(0);
            float error = still;
            for (int y = -2; y <= 2; y++) {
                for (int x = -2; x <= 2; x++) {
                    if (x == 0 && y == 0) continue;
                    ivec2 d = ivec2(x, y) * stepPx;
                    float cost = matchCost(source, dest, center, d, spacing, size) + 0.0006 * length(vec2(d));
                    if (cost < error) { best = d; error = cost; }
                }
            }
            for (int level = 0; level < 3; level++) {
                stepPx = max(1, stepPx / 2);
                ivec2 previousBest = best;
                for (int y = -1; y <= 1; y++) {
                    for (int x = -1; x <= 1; x++) {
                        if (x == 0 && y == 0) continue;
                        ivec2 d = previousBest + ivec2(x, y) * stepPx;
                        float cost = matchCost(source, dest, center, d, spacing, size) + 0.0006 * length(vec2(d));
                        if (cost < error) { best = d; error = cost; }
                    }
                }
                if (stepPx == 1) break;
            }
            return error < min(0.14, still * 0.75) ? vec2(best) : vec2(0.0);
        }

        void main() {
            ivec2 size = textureSize(uFirst, 0);
            ivec2 center = ivec2(uv * vec2(size));
            int stepPx = clamp(min(size.x, size.y) / 96, 5, 14);
            vec2 forward = searchVector(uFirst, uSecond, center, size, stepPx);
            vec2 backward = searchVector(uSecond, uFirst, center, size, stepPx);
            field = (vec4(forward, backward) + 128.0) / 255.0;
        }
    """, linear = true)

    fun estimate(first: Int, second: Int): Int {
        pass.draw(first, second)
        return pass.texture
    }

    fun release() = pass.release()
}
