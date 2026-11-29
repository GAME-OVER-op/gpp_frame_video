package com.gppfrc.video.gl

import android.opengl.GLES30

/**
 * Adaptive temporal blend used to synthesize an intermediate frame between two
 * real frames (prev, cur).
 *
 * This is a direct port of the GLES fragment shader in the gpp_frc_repo Zygisk
 * module (jni/frame_gen.cpp), which is kept in sync with the Vulkan compute
 * shader jni/blend.comp. The original adaptive blend remains the fallback
 * where bidirectional motion does not give a reliable correspondence.
 */
class BlendProgram {

    private val vertex = """#version 300 es
        in vec2 aPosition;
        void main() {
            gl_Position = vec4(aPosition, 0.0, 1.0);
        }
    """.trimIndent()

    // Adaptive-blend fallback based on jni/frame_gen.cpp / jni/blend.comp.
    private val fragment = """#version 300 es
        precision highp float;
        precision highp sampler2D;

        out vec4 o;

        uniform sampler2D prevTex;
        uniform sampler2D curTex;
        uniform sampler2D motionTex;
        uniform float baseAlpha;
        uniform float diffThreshold;
        uniform float diffSoftness;
        uniform float motionStrength;
        uniform int blurRadius;

        float sat(float x) { return clamp(x, 0.0, 1.0); }
        float luma(vec3 c) { return dot(c, vec3(0.299, 0.587, 0.114)); }
        float max3(vec3 v) { return max(v.x, max(v.y, v.z)); }

        ivec2 clampPx(ivec2 p, ivec2 sz) {
            return clamp(p, ivec2(0), sz - ivec2(1));
        }

        vec4 loadPrev(ivec2 p, ivec2 sz) { return texelFetch(prevTex, clampPx(p, sz), 0); }
        vec4 loadCur(ivec2 p, ivec2 sz)  { return texelFetch(curTex,  clampPx(p, sz), 0); }

        float colorDelta(vec3 a, vec3 b) {
            float ld = abs(luma(b - a));
            float cd = max3(abs(b - a));
            return max(ld, cd * 0.72);
        }

        vec4 motionAt(vec2 uv) { return texture(motionTex, uv) * 255.0 - 128.0; }

        bool outside(vec2 uv) {
            return any(lessThan(uv, vec2(0.0))) || any(greaterThan(uv, vec2(1.0)));
        }

        bool compensate(vec2 p, vec2 pixel, float t, out vec4 result) {
            vec4 initial = motionAt(p);
            vec2 f = motionAt(p - initial.xy * t * pixel).xy;
            vec2 b = motionAt(p - initial.zw * (1.0 - t) * pixel).zw;
            float magnitude = max(length(f), length(b));
            // Opposite directions should agree. Reject static, ambiguous and occluded areas.
            if (magnitude < 1.5 || length(f + b) > max(2.0, magnitude * 0.46)) return false;
            vec2 a = p - f * t * pixel;
            vec2 z = p - b * (1.0 - t) * pixel;
            if (outside(a) || outside(z)) return false;
            vec4 prev = texture(prevTex, a);
            vec4 cur = texture(curTex, z);
            if (colorDelta(prev.rgb, cur.rgb) > 0.12) return false;
            result = mix(prev, cur, t);
            return true;
        }

        float frameDeltaAt(ivec2 p, ivec2 sz) {
            return colorDelta(loadPrev(p, sz).rgb, loadCur(p, sz).rgb);
        }

        float neighborAvgDelta(ivec2 p, ivec2 sz) {
            float d = frameDeltaAt(p, sz) * 0.36;
            d += frameDeltaAt(p + ivec2( 1,  0), sz) * 0.16;
            d += frameDeltaAt(p + ivec2(-1,  0), sz) * 0.16;
            d += frameDeltaAt(p + ivec2( 0,  1), sz) * 0.16;
            d += frameDeltaAt(p + ivec2( 0, -1), sz) * 0.16;
            return d;
        }

        float neighborMaxDelta(ivec2 p, ivec2 sz) {
            float d = frameDeltaAt(p, sz);
            d = max(d, frameDeltaAt(p + ivec2( 1,  0), sz));
            d = max(d, frameDeltaAt(p + ivec2(-1,  0), sz));
            d = max(d, frameDeltaAt(p + ivec2( 0,  1), sz));
            d = max(d, frameDeltaAt(p + ivec2( 0, -1), sz));
            return d;
        }

        vec4 blurCur5(ivec2 p, ivec2 sz) {
            vec4 c = loadCur(p, sz) * 0.40;
            c += loadCur(p + ivec2( 1,  0), sz) * 0.15;
            c += loadCur(p + ivec2(-1,  0), sz) * 0.15;
            c += loadCur(p + ivec2( 0,  1), sz) * 0.15;
            c += loadCur(p + ivec2( 0, -1), sz) * 0.15;
            return c;
        }

        vec4 blurCur9(ivec2 p, ivec2 sz) {
            vec4 c = blurCur5(p, sz) * 0.70;
            c += loadCur(p + ivec2( 1,  1), sz) * 0.075;
            c += loadCur(p + ivec2(-1,  1), sz) * 0.075;
            c += loadCur(p + ivec2( 1, -1), sz) * 0.075;
            c += loadCur(p + ivec2(-1, -1), sz) * 0.075;
            return c;
        }

        float shiftedDelta(ivec2 p, ivec2 dir, ivec2 sz) {
            return colorDelta(loadPrev(p, sz).rgb, loadCur(p + dir * 2, sz).rgb);
        }

        vec2 bestPanDir(ivec2 p, ivec2 sz, float centerDelta, out float dirConfidence) {
            float eR = shiftedDelta(p, ivec2( 1,  0), sz);
            float eL = shiftedDelta(p, ivec2(-1,  0), sz);
            float eD = shiftedDelta(p, ivec2( 0,  1), sz);
            float eU = shiftedDelta(p, ivec2( 0, -1), sz);

            float best = eR; vec2 dir = vec2( 1.0,  0.0);
            if (eL < best) { best = eL; dir = vec2(-1.0,  0.0); }
            if (eD < best) { best = eD; dir = vec2( 0.0,  1.0); }
            if (eU < best) { best = eU; dir = vec2( 0.0, -1.0); }

            float improvement = centerDelta - best;
            dirConfidence = sat(improvement / max(diffSoftness * 0.65, 1e-4));
            return dir;
        }

        vec4 directionalCurBlur(ivec2 p, ivec2 sz, vec2 dir) {
            ivec2 d = ivec2(round(dir));
            vec4 c = loadCur(p, sz) * 0.44;
            c += loadCur(p + d,     sz) * 0.22;
            c += loadCur(p - d,     sz) * 0.22;
            c += loadCur(p + d * 2, sz) * 0.06;
            c += loadCur(p - d * 2, sz) * 0.06;
            return c;
        }

        float edgeStrength(ivec2 p, ivec2 sz) {
            float cx = luma(loadCur(p + ivec2( 1, 0), sz).rgb) - luma(loadCur(p + ivec2(-1, 0), sz).rgb);
            float cy = luma(loadCur(p + ivec2( 0, 1), sz).rgb) - luma(loadCur(p + ivec2( 0,-1), sz).rgb);
            return abs(cx) + abs(cy);
        }

        void neighborhoodBounds(ivec2 p, ivec2 sz, out vec3 mn, out vec3 mx) {
            vec3 c0 = loadCur(p, sz).rgb;
            vec3 p0 = loadPrev(p, sz).rgb;
            mn = min(c0, p0);
            mx = max(c0, p0);

            vec3 s;
            s = loadCur(p + ivec2( 1,  0), sz).rgb; mn = min(mn, s); mx = max(mx, s);
            s = loadCur(p + ivec2(-1,  0), sz).rgb; mn = min(mn, s); mx = max(mx, s);
            s = loadCur(p + ivec2( 0,  1), sz).rgb; mn = min(mn, s); mx = max(mx, s);
            s = loadCur(p + ivec2( 0, -1), sz).rgb; mn = min(mn, s); mx = max(mx, s);

            s = loadPrev(p + ivec2( 1,  0), sz).rgb; mn = min(mn, s); mx = max(mx, s);
            s = loadPrev(p + ivec2(-1,  0), sz).rgb; mn = min(mn, s); mx = max(mx, s);
            s = loadPrev(p + ivec2( 0,  1), sz).rgb; mn = min(mn, s); mx = max(mx, s);
            s = loadPrev(p + ivec2( 0, -1), sz).rgb; mn = min(mn, s); mx = max(mx, s);
        }

        void main() {
            ivec2 sz = textureSize(curTex, 0);
            ivec2 p  = clampPx(ivec2(gl_FragCoord.xy), sz);

            vec4 warped;
            vec2 pixel = 1.0 / vec2(sz);
            if (compensate(gl_FragCoord.xy * pixel, pixel, baseAlpha, warped)) {
                o = warped;
                return;
            }

            vec4 prev = loadPrev(p, sz);
            vec4 cur  = loadCur(p, sz);

            float centerDelta = colorDelta(prev.rgb, cur.rgb);
            if (centerDelta < 0.008) {
                o = mix(prev, cur, baseAlpha);
                return;
            }
            float avgDelta    = neighborAvgDelta(p, sz);
            float maxDelta    = neighborMaxDelta(p, sz);
            float hi          = diffThreshold + max(diffSoftness, 1e-4);

            float dirConf;
            vec2 dir = bestPanDir(p, sz, centerDelta, dirConf);

            float reactive = smoothstep(diffThreshold, hi, max(centerDelta, avgDelta * 0.85));
            reactive = sat(reactive * motionStrength);
            reactive = min(reactive, 0.90);

            float composition = smoothstep(diffThreshold * 0.82, hi * 1.08, mix(avgDelta, maxDelta, 0.35));
            composition = sat(composition * (0.70 + 0.45 * motionStrength));

            float instability = smoothstep(hi * 1.15, hi * 2.15, max(maxDelta, centerDelta * 1.25));

            float edge = edgeStrength(p, sz);
            float staticSharp = smoothstep(0.16, 0.42, edge) * (1.0 - smoothstep(diffThreshold, hi, centerDelta));

            float pan = dirConf * composition;
            reactive = sat(reactive + instability * 0.12 + pan * 0.06 + staticSharp * 0.10);

            float a = sat(baseAlpha);
            float curReactiveAlpha = mix(0.86, 0.91, instability);
            float alpha = mix(a, curReactiveAlpha, reactive);
            vec4 temporal = mix(prev, cur, alpha);

            vec4 curSoft = (blurRadius >= 2) ? blurCur9(p, sz) : blurCur5(p, sz);
            vec4 dirSoft = directionalCurBlur(p, sz, dir);
            curSoft = mix(curSoft, dirSoft, sat(pan * 0.75));

            float detail = length(cur.rgb - blurCur5(p, sz).rgb);
            float detailModeration = smoothstep(0.06, 0.24, detail);
            float blurAmt = composition * (blurRadius > 0 ? 0.34 : 0.0);
            blurAmt *= mix(1.0, 0.74, detailModeration);
            blurAmt *= mix(1.0, 0.48, staticSharp);
            blurAmt = sat(blurAmt + pan * 0.10);

            vec4 softCurrent = mix(cur, curSoft, blurAmt);
            float resetMix = max(blurAmt, instability * 0.40);
            vec4 outc = mix(temporal, softCurrent, resetMix);

            vec3 mn, mx;
            neighborhoodBounds(p, sz, mn, mx);
            float chroma = max3(abs(cur.rgb - prev.rgb));
            float margin = mix(0.020, 0.064, max(composition, instability));
            margin += chroma * 0.045;
            outc.rgb = clamp(outc.rgb, mn - vec3(margin), mx + vec3(margin));
            o = outc;
        }
    """.trimIndent()

    private val program = GlUtil.createProgram(vertex, fragment)
    private val aPosition = GLES30.glGetAttribLocation(program, "aPosition")
    private val uPrev = GLES30.glGetUniformLocation(program, "prevTex")
    private val uCur = GLES30.glGetUniformLocation(program, "curTex")
    private val uMotion = GLES30.glGetUniformLocation(program, "motionTex")
    private val uBaseAlpha = GLES30.glGetUniformLocation(program, "baseAlpha")
    private val uDiffThreshold = GLES30.glGetUniformLocation(program, "diffThreshold")
    private val uDiffSoftness = GLES30.glGetUniformLocation(program, "diffSoftness")
    private val uMotionStrength = GLES30.glGetUniformLocation(program, "motionStrength")
    private val uBlurRadius = GLES30.glGetUniformLocation(program, "blurRadius")
    private val quad = GlUtil.createFloatBuffer(GlUtil.FULLSCREEN_QUAD)

    fun draw(
        prevTexId: Int,
        curTexId: Int,
        motionTexId: Int,
        t: Float,
        diffThreshold: Float,
        diffSoftness: Float,
        motionStrength: Float,
        blurRadius: Int,
    ) {
        GLES30.glUseProgram(program)

        quad.position(0)
        GLES30.glVertexAttribPointer(aPosition, 2, GLES30.GL_FLOAT, false, 16, quad)
        GLES30.glEnableVertexAttribArray(aPosition)

        GLES30.glActiveTexture(GLES30.GL_TEXTURE0)
        GLES30.glBindTexture(GLES30.GL_TEXTURE_2D, prevTexId)
        GLES30.glUniform1i(uPrev, 0)

        GLES30.glActiveTexture(GLES30.GL_TEXTURE1)
        GLES30.glBindTexture(GLES30.GL_TEXTURE_2D, curTexId)
        GLES30.glUniform1i(uCur, 1)

        GLES30.glActiveTexture(GLES30.GL_TEXTURE2)
        GLES30.glBindTexture(GLES30.GL_TEXTURE_2D, motionTexId)
        GLES30.glUniform1i(uMotion, 2)

        GLES30.glUniform1f(uBaseAlpha, t)
        GLES30.glUniform1f(uDiffThreshold, diffThreshold)
        GLES30.glUniform1f(uDiffSoftness, diffSoftness)
        GLES30.glUniform1f(uMotionStrength, motionStrength)
        GLES30.glUniform1i(uBlurRadius, blurRadius)

        GLES30.glDrawArrays(GLES30.GL_TRIANGLE_STRIP, 0, 4)

        GLES30.glDisableVertexAttribArray(aPosition)
        GLES30.glBindTexture(GLES30.GL_TEXTURE_2D, 0)
        GLES30.glActiveTexture(GLES30.GL_TEXTURE1)
        GLES30.glBindTexture(GLES30.GL_TEXTURE_2D, 0)
        GLES30.glActiveTexture(GLES30.GL_TEXTURE0)
        GLES30.glBindTexture(GLES30.GL_TEXTURE_2D, 0)
    }
}
