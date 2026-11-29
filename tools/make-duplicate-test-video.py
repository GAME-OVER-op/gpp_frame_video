#!/usr/bin/env python3
"""Generate 60 FPS with 24 FPS motion, a long hold, a cut and a small local change."""

import os
from pathlib import Path
import subprocess


WIDTH, HEIGHT = 160, 96


def picture(pose, second_scene, blink):
    pixels = bytearray()
    for y in range(HEIGHT):
        for x in range(WIDTH):
            if second_scene:
                color = (35, 54, 70) if blink and 110 <= x < 118 and 44 <= y < 49 else (212, 233, 229)
            else:
                # Textured foreground over a dark background, moving six pixels per pose.
                local_x = x - (20 + 6 * pose)
                if 0 <= local_x < 34 and 29 <= y < 69:
                    detail = (local_x * 13 + y * 19 + (local_x * y) % 23) % 80
                    color = (160 + detail, 65 + detail, 42 + detail)
                else:
                    color = (16, 30, 45)
            pixels.extend(color)
    return pixels


def main():
    asset = Path(__file__).resolve().parents[1] / "app/src/androidTest/assets/repeated-animation-60.mp4"
    cmd = [
        os.environ.get("FFMPEG", "ffmpeg"), "-hide_banner", "-loglevel", "error", "-y",
        "-f", "rawvideo", "-pix_fmt", "rgb24", "-s", f"{WIDTH}x{HEIGHT}", "-r", "60", "-i", "pipe:0",
        "-f", "lavfi", "-i", "sine=frequency=440:sample_rate=48000:duration=1",
        "-t", "1", "-c:v", "libx264", "-profile:v", "baseline", "-pix_fmt", "yuv420p",
        "-crf", "15", "-threads", "1", "-g", "60", "-c:a", "aac", "-b:a", "48k", "-movflags", "+faststart", str(asset),
    ]
    poses = [picture(pose, False, False) for pose in range(10)]
    second_scene = [picture(0, True, blink) for blink in (False, True)]
    with subprocess.Popen(cmd, stdin=subprocess.PIPE) as video:
        for n in range(60):
            video.stdin.write(poses[min(n * 24 // 60, 9)] if n < 48 else second_scene[int(n >= 54)])
        video.stdin.close()
        if video.wait():
            raise SystemExit("FFmpeg did not generate the fixture")


if __name__ == "__main__":
    main()
