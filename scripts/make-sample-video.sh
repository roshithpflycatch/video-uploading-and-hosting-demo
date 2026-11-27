#!/usr/bin/env bash
# Generates a playable test video with FFmpeg's testsrc2 pattern (moving shapes, frame counter,
# 440 Hz tone). Default: ~2 minutes, 1080p, a few MB.
#
#   scripts/make-sample-video.sh                       # ./sample/sample-2min.mp4
#   scripts/make-sample-video.sh -d 30 -o /tmp/a.mp4   # 30 s
#   scripts/make-sample-video.sh --size-mb 1100        # constant-bitrate padded to ~1.1 GB (for big-upload tests)
#
# Uses a local ffmpeg when present, otherwise the ffmpeg inside the transcoder image
# (so the only requirement is Docker).
set -euo pipefail

DURATION=120
OUT=""
SIZE_MB=""
RES="1920x1080"
FPS=30

while [[ $# -gt 0 ]]; do
  case "$1" in
    -d|--duration) DURATION="$2"; shift 2 ;;
    -o|--out)      OUT="$2"; shift 2 ;;
    --size-mb)     SIZE_MB="$2"; shift 2 ;;
    -r|--res)      RES="$2"; shift 2 ;;
    -h|--help)     sed -n '2,13p' "$0"; exit 0 ;;
    *) echo "unknown option: $1" >&2; exit 2 ;;
  esac
done

ROOT="$(cd "$(dirname "${BASH_SOURCE[0]}")/.." && pwd)"
OUT="${OUT:-$ROOT/sample/sample-${DURATION}s.mp4}"
mkdir -p "$(dirname "$OUT")"
OUT_DIR="$(cd "$(dirname "$OUT")" && pwd)"
OUT_FILE="$(basename "$OUT")"

VIDEO_RATE=(-b:v 4M -maxrate 5M -bufsize 8M)
if [[ -n "$SIZE_MB" ]]; then
  # total bits / duration, minus the audio track; CBR + NAL filler makes the size predictable
  KBPS=$(( SIZE_MB * 8 * 1024 / DURATION - 128 ))
  VIDEO_RATE=(-b:v "${KBPS}k" -minrate "${KBPS}k" -maxrate "${KBPS}k" -bufsize "$((KBPS * 2))k"
              -x264-params "nal-hrd=cbr:force-cfr=1")
  echo "Target: ~${SIZE_MB} MB => ${KBPS} kbit/s constant bitrate"
fi

ARGS=(-hide_banner -y -loglevel warning -stats
  -f lavfi -i "testsrc2=size=${RES}:rate=${FPS}"
  -f lavfi -i "sine=frequency=440:sample_rate=48000"
  -t "$DURATION"
  -c:v libx264 -preset veryfast -pix_fmt yuv420p "${VIDEO_RATE[@]}"
  -c:a aac -b:a 128k -movflags +faststart)

if command -v ffmpeg >/dev/null 2>&1; then
  echo "Using local ffmpeg"
  ffmpeg "${ARGS[@]}" "$OUT"
else
  echo "No local ffmpeg: using the transcoder image (docker compose build transcoder, first time only)"
  ( cd "$ROOT" && docker compose build transcoder >/dev/null )
  ( cd "$ROOT" && docker compose run --rm --no-deps --user "$(id -u):$(id -g)" \
      -v "$OUT_DIR:/out" --entrypoint ffmpeg transcoder "${ARGS[@]}" "/out/$OUT_FILE" )
fi
ls -lh "$OUT"
