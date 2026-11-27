#!/usr/bin/env bash
# End-to-end acceptance checks against the RUNNING stack (docker compose up --build first).
#
#   scripts/smoke-test.sh [video-file]      # default: generates ./sample/sample-120s.mp4 (~2 min of testsrc)
#
# Covers: app loads, upload -> READY, signed HLS playback, caching, and the 403 cases of criterion 6.
# Needs: curl, jq, python3 (docker only if a sample video has to be generated).
set -uo pipefail

ROOT="$(cd "$(dirname "${BASH_SOURCE[0]}")/.." && pwd)"
BASE="${BASE:-http://localhost:8080}"
FILE="${1:-$ROOT/sample/sample-120s.mp4}"
pass=0; fail=0

check() {  # check "<description>" <expected> <actual>
  if [[ "$2" == "$3" ]]; then printf '  \033[32mPASS\033[0m %s\n' "$1"; pass=$((pass+1))
  else printf '  \033[31mFAIL\033[0m %s (expected %s, got %s)\n' "$1" "$2" "$3"; fail=$((fail+1)); fi
}
code() { curl -s -o /dev/null -w '%{http_code}' "$@"; }

for t in curl jq python3; do command -v "$t" >/dev/null || { echo "missing: $t"; exit 2; }; done
[[ -f "$FILE" ]] || "$ROOT/scripts/make-sample-video.sh" -o "$FILE"

echo "== 1. app is up"
check "GET / serves the Angular app" 200 "$(code "$BASE/")"
check "API rejects anonymous calls" 401 "$(code "$BASE/api/videos")"

echo "== 2. upload $(basename "$FILE") and wait for READY"
OUT="$("$ROOT/scripts/upload_cli.py" "$FILE" --base "$BASE" --title "smoke test" 2>&1 | tr '\r' '\n')"
echo "$OUT" | sed 's/^/    /' | grep -E 'status=|complete|renditions'
VID="$(echo "$OUT" | tail -1)"
check "video reached READY" READY "$(echo "$OUT" | grep -c 'status=READY' | sed 's/1/READY/')"

TOKEN="$(curl -s -X POST "$BASE/api/auth/login" -H 'content-type: application/json' -d '{"username":"user","password":"user"}' | jq -r .accessToken)"
PB="$(curl -s "$BASE/api/videos/$VID/playback" -H "Authorization: Bearer $TOKEN")"
URL="$(echo "$PB" | jq -r .url)"; DIR="${URL%master.m3u8}"
NAMES="$(echo "$PB" | jq -r '.renditions[].name' | tr '\n' ' ')"

echo "== 3. signed playback straight from nginx (renditions: $NAMES)"
check "master.m3u8 with a valid token" 200 "$(code "$BASE$URL")"
check "master playlist MIME type" application/vnd.apple.mpegurl "$(curl -s -o /dev/null -w '%{content_type}' "$BASE$URL")"
for r in $(echo "$PB" | jq -r '.renditions[].name'); do
  check "$r playlist (relative URI inherits the token)" 200 "$(code "$BASE${DIR}$r/index.m3u8")"
  check "$r media segment is video/iso.segment" video/iso.segment "$(curl -s -o /dev/null -w '%{content_type}' "$BASE${DIR}$r/seg_00000.m4s")"
done
curl -s -o /dev/null "$BASE${DIR}360p/seg_00001.m4s" 2>/dev/null
check "second fetch of a segment is served from the nginx cache" HIT \
  "$(curl -s -D - -o /dev/null "$BASE${DIR}360p/seg_00001.m4s" | tr -d '\r' | awk -F': ' 'tolower($1)=="x-cache-status"{print $2}')"
check "playlist is gzip-compressed on request" gzip \
  "$(curl -s -D - -o /dev/null -H 'Accept-Encoding: gzip' "$BASE$URL" | tr -d '\r' | awk -F': ' 'tolower($1)=="content-encoding"{print $2}')"

echo "== 4. criterion 6: no valid token => 403 from nginx"
TK="$(echo "$URL" | cut -d/ -f3)"; EXP="$(echo "$URL" | cut -d/ -f4)"
check "no token"                          403 "$(code "$BASE/hls/$VID/v1/360p/seg_00000.m4s")"
check "garbage token"                     403 "$(code "$BASE/hls/AAAAAAAAAAAAAAAAAAAAAA/$EXP/$VID/v1/360p/seg_00000.m4s")"
check "expiry tampered with"              403 "$(code "$BASE/hls/$TK/$((EXP+60))/$VID/v1/360p/seg_00000.m4s")"
check "token replayed on another video"   403 "$(code "$BASE/hls/$TK/$EXP/00000000-0000-0000-0000-000000000000/v1/360p/seg_00000.m4s")"
SECRET="${HLS_SIGNING_SECRET:-change-me-hls-signing-secret}"; PAST=$(( $(date +%s) - 30 ))
OLD="$(python3 -c "import hashlib,base64;print(base64.urlsafe_b64encode(hashlib.md5(f'$PAST/hls/$VID/ $SECRET'.encode()).digest()).rstrip(b'=').decode())")"
check "correctly signed but expired"      403 "$(code "$BASE/hls/$OLD/$PAST/$VID/v1/360p/seg_00000.m4s")"
check "hls bucket is not reachable through /storage"  403 "$(code "$BASE/storage/hls/$VID/v1/master.m3u8")"
check "raw upload is not downloadable via /storage" 403 "$(code "$BASE/storage/raw/$VID/source.mp4")"

echo; echo "passed: $pass   failed: $fail"
[[ $fail -eq 0 ]]
