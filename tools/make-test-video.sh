#!/usr/bin/env bash
set -euo pipefail

ffmpeg=${FFMPEG:-ffmpeg}
out=app/src/androidTest/assets/rotated-vfr-avc-aac.mp4
tmp=$(mktemp -d)
trap 'rm -rf "$tmp"' EXIT
mkdir -p "$(dirname "$out")"
"$ffmpeg" -hide_banner -loglevel error -y \
  -f lavfi -i 'testsrc2=size=160x96:rate=12:duration=1' \
  -f lavfi -i 'sine=frequency=440:sample_rate=48000:duration=1' \
  -vf 'select=not(eq(n\,2)+eq(n\,5)+eq(n\,6))' -fps_mode vfr \
  -c:v libx264 -profile:v baseline -pix_fmt yuv420p -threads 1 \
  -c:a aac -ac 1 -b:a 48k "$tmp/fixture.mp4"
"$ffmpeg" -hide_banner -loglevel error -y -display_rotation 90 -i "$tmp/fixture.mp4" \
  -codec copy -movflags +faststart "$out"
