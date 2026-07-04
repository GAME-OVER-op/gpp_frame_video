#!/usr/bin/env python3
"""Desktop reference implementation of the gpp_frc_repo adaptive temporal blend.

This mirrors jni/frame_gen.cpp / jni/blend.comp so you can validate the frame
generation logic on a PC without building the Android APK. It reads a video,
synthesizes (factor-1) intermediate frames between every pair of real frames
using the exact same math, and writes a smoother video.

Usage:
    pip install numpy opencv-python
    python blend_reference.py input.mp4 output.mp4 --factor 2

The pixel math is intentionally identical to the GLSL shader. It is written with
NumPy array shifts instead of per-pixel texelFetch, but produces the same result.
"""
import argparse
import numpy as np
import cv2

# Defaults from jni/config.cpp
DIFF_THRESHOLD = 0.055
DIFF_SOFTNESS = 0.18
MOTION_STRENGTH = 0.85
BLUR_RADIUS = 1


def sat(x):
    return np.clip(x, 0.0, 1.0)


def luma(img):
    # img: HxWx3 in RGB order, float 0..1
    return img[..., 0] * 0.299 + img[..., 1] * 0.587 + img[..., 2] * 0.114


def max3(img):
    return np.max(img, axis=-1)


def shift(img, dx, dy):
    """Shift with clamp-to-edge, matching clampPx in the shader.
    Reading pixel (p + (dx,dy)) => np.roll then clamp edges by edge replication."""
    out = np.empty_like(img)
    h, w = img.shape[:2]
    xs = np.clip(np.arange(w) + dx, 0, w - 1)
    ys = np.clip(np.arange(h) + dy, 0, h - 1)
    out = img[ys][:, xs]
    return out


def color_delta(a, b):
    ld = np.abs(luma(b - a))
    cd = max3(np.abs(b - a))
    return np.maximum(ld, cd * 0.72)


def blend(prev, cur, t):
    """prev, cur: HxWx3 float RGB 0..1. Returns intermediate frame at position t."""
    thr = DIFF_THRESHOLD
    soft = DIFF_SOFTNESS
    motion = MOTION_STRENGTH
    hi = thr + max(soft, 1e-4)

    def smoothstep(edge0, edge1, x):
        u = sat((x - edge0) / max(edge1 - edge0, 1e-6))
        return u * u * (3.0 - 2.0 * u)

    center = color_delta(prev, cur)

    # neighbor avg / max deltas
    d_r = color_delta(prev, shift(cur, 1, 0))
    # frameDeltaAt(p+dir) = colorDelta(prev(p+dir), cur(p+dir)); shift both.
    def frame_delta_shift(dx, dy):
        return color_delta(shift(prev, dx, dy), shift(cur, dx, dy))

    fd = center
    fdR = frame_delta_shift(1, 0)
    fdL = frame_delta_shift(-1, 0)
    fdD = frame_delta_shift(0, 1)
    fdU = frame_delta_shift(0, -1)
    avg = fd * 0.36 + (fdR + fdL + fdD + fdU) * 0.16
    mx = np.maximum.reduce([fd, fdR, fdL, fdD, fdU])

    # pan direction (cheap): colorDelta(prev(p), cur(p+dir*2))
    eR = color_delta(prev, shift(cur, 2, 0))
    eL = color_delta(prev, shift(cur, -2, 0))
    eD = color_delta(prev, shift(cur, 0, 2))
    eU = color_delta(prev, shift(cur, 0, -2))
    best = np.minimum.reduce([eR, eL, eD, eU])
    improvement = center - best
    dir_conf = sat(improvement / max(soft * 0.65, 1e-4))

    reactive = smoothstep(thr, hi, np.maximum(center, avg * 0.85))
    reactive = sat(reactive * motion)
    reactive = np.minimum(reactive, 0.90)

    composition = smoothstep(thr * 0.82, hi * 1.08, avg * 0.65 + mx * 0.35)
    composition = sat(composition * (0.70 + 0.45 * motion))

    instability = smoothstep(hi * 1.15, hi * 2.15, np.maximum(mx, center * 1.25))

    # edge strength on cur (luma gradient)
    lc = luma(cur)
    cx = shift(lc[..., None], 1, 0)[..., 0] - shift(lc[..., None], -1, 0)[..., 0]
    cy = shift(lc[..., None], 0, 1)[..., 0] - shift(lc[..., None], 0, -1)[..., 0]
    edge = np.abs(cx) + np.abs(cy)
    static_sharp = smoothstep(0.16, 0.42, edge) * (1.0 - smoothstep(thr, hi, center))

    pan = dir_conf * composition
    reactive = sat(reactive + instability * 0.12 + pan * 0.06 + static_sharp * 0.10)

    a = sat(t)
    cur_reactive_alpha = 0.86 * (1 - instability) + 0.91 * instability
    alpha = a * (1 - reactive) + cur_reactive_alpha * reactive
    alpha = alpha[..., None]
    temporal = prev * (1 - alpha) + cur * alpha

    # blur cur (5-tap)
    cur_soft = (cur * 0.40 + shift(cur, 1, 0) * 0.15 + shift(cur, -1, 0) * 0.15
                + shift(cur, 0, 1) * 0.15 + shift(cur, 0, -1) * 0.15)

    detail = np.linalg.norm(cur - cur_soft, axis=-1)
    detail_moderation = smoothstep(0.06, 0.24, detail)
    blur_amt = composition * (0.34 if BLUR_RADIUS > 0 else 0.0)
    blur_amt = blur_amt * (1.0 - 0.26 * detail_moderation)
    blur_amt = blur_amt * (1.0 - 0.52 * static_sharp)
    blur_amt = sat(blur_amt + pan * 0.10)[..., None]

    soft_current = cur * (1 - blur_amt) + cur_soft * blur_amt
    reset_mix = np.maximum(blur_amt[..., 0], instability * 0.40)[..., None]
    outc = temporal * (1 - reset_mix) + soft_current * reset_mix

    # neighborhood color clipping
    mn = np.minimum(cur, prev)
    mxc = np.maximum(cur, prev)
    for (dx, dy) in [(1, 0), (-1, 0), (0, 1), (0, -1)]:
        sc = shift(cur, dx, dy)
        sp = shift(prev, dx, dy)
        mn = np.minimum(np.minimum(mn, sc), sp)
        mxc = np.maximum(np.maximum(mxc, sc), sp)
    chroma = max3(np.abs(cur - prev))
    margin = (0.020 * (1 - np.maximum(composition, instability))
              + 0.064 * np.maximum(composition, instability))
    margin = margin + chroma * 0.045
    margin = margin[..., None]
    outc = np.clip(outc, mn - margin, mxc + margin)
    return outc


def main():
    ap = argparse.ArgumentParser()
    ap.add_argument("input")
    ap.add_argument("output")
    ap.add_argument("--factor", type=int, default=2, choices=[2, 3, 4])
    args = ap.parse_args()

    cap = cv2.VideoCapture(args.input)
    fps = cap.get(cv2.CAP_PROP_FPS) or 30.0
    w = int(cap.get(cv2.CAP_PROP_FRAME_WIDTH))
    h = int(cap.get(cv2.CAP_PROP_FRAME_HEIGHT))
    out_fps = fps * args.factor
    fourcc = cv2.VideoWriter_fourcc(*"mp4v")
    writer = cv2.VideoWriter(args.output, fourcc, out_fps, (w, h))

    ok, prev_bgr = cap.read()
    if not ok:
        raise SystemExit("empty video")
    writer.write(prev_bgr)
    prev = cv2.cvtColor(prev_bgr, cv2.COLOR_BGR2RGB).astype(np.float32) / 255.0

    n = 1
    while True:
        ok, cur_bgr = cap.read()
        if not ok:
            break
        cur = cv2.cvtColor(cur_bgr, cv2.COLOR_BGR2RGB).astype(np.float32) / 255.0
        for k in range(1, args.factor):
            t = k / args.factor
            mid = blend(prev, cur, t)
            mid_bgr = cv2.cvtColor((np.clip(mid, 0, 1) * 255).astype(np.uint8), cv2.COLOR_RGB2BGR)
            writer.write(mid_bgr)
        writer.write(cur_bgr)
        prev = cur
        n += 1

    cap.release()
    writer.release()
    print(f"done: {n} real frames -> ~{n * args.factor} output frames at {out_fps:.1f} fps")


if __name__ == "__main__":
    main()
