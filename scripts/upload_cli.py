#!/usr/bin/env python3
"""Command-line uploader that follows exactly the same protocol as the browser:

  login -> POST /api/videos -> parallel presigned PUTs (10 MiB parts, straight to object storage)
        -> POST /upload/complete -> poll until READY -> fetch the signed master playlist

Standard library only. Handy for load/acceptance tests without a browser:

  scripts/upload_cli.py sample/sample-120s.mp4
  scripts/upload_cli.py big.mp4 --user admin --password admin --parallel 4 --no-wait
"""
import argparse
import json
import os
import sys
import threading
import time
import urllib.error
import urllib.request
from concurrent.futures import ThreadPoolExecutor


def call(base, method, path, token=None, body=None):
    data = json.dumps(body).encode() if body is not None else None
    req = urllib.request.Request(base + path, data=data, method=method)
    req.add_header("Content-Type", "application/json")
    if token:
        req.add_header("Authorization", "Bearer " + token)
    try:
        with urllib.request.urlopen(req, timeout=60) as r:
            raw = r.read()
            return json.loads(raw) if raw else None
    except urllib.error.HTTPError as e:
        raise SystemExit(f"{method} {path} -> HTTP {e.code}: {e.read().decode(errors='replace')}")


def put_part(url, data, tries=5):
    delay = 1
    for attempt in range(1, tries + 1):
        try:
            req = urllib.request.Request(url, data=data, method="PUT")
            with urllib.request.urlopen(req, timeout=300) as r:
                return r.headers["ETag"]
        except Exception as e:  # noqa: BLE001 - retry any transport error
            if attempt == tries:
                raise
            print(f"  part failed ({e}); retry in {delay}s", file=sys.stderr)
            time.sleep(delay)
            delay *= 2


def main():
    ap = argparse.ArgumentParser(description=__doc__, formatter_class=argparse.RawDescriptionHelpFormatter)
    ap.add_argument("file")
    ap.add_argument("--base", default="http://localhost:8080")
    ap.add_argument("--user", default="user")
    ap.add_argument("--password", default=None, help="defaults to the username")
    ap.add_argument("--title", default=None)
    ap.add_argument("--parallel", type=int, default=4)
    ap.add_argument("--no-wait", action="store_true", help="do not wait for transcoding")
    a = ap.parse_args()

    size = os.path.getsize(a.file)
    name = os.path.basename(a.file)
    token = call(a.base, "POST", "/api/auth/login",
                 body={"username": a.user, "password": a.password or a.user})["accessToken"]

    init = call(a.base, "POST", "/api/videos", token, {
        "title": a.title or name, "filename": name, "sizeBytes": size, "contentType": "video/mp4",
        "fingerprint": f"{name}-{size}-{int(os.path.getmtime(a.file) * 1000)}"})
    vid, part_size, count = init["videoId"], init["partSize"], init["partCount"]
    urls = {p["partNumber"]: p["url"] for p in init["parts"]}
    print(f"video {vid}: {size / 1e6:.1f} MB in {count} parts of {part_size >> 20} MiB")

    lock = threading.Lock()
    done = [0]
    t0 = time.time()
    etags = {}

    def url_for(n):
        with lock:
            if n in urls:
                return urls[n]
        batch = [k for k in range(n, min(n + 50, count + 1))]
        got = call(a.base, "POST", f"/api/videos/{vid}/parts/urls", token, {"partNumbers": batch})
        with lock:
            urls.update({p["partNumber"]: p["url"] for p in got["parts"]})
            return urls[n]

    def upload(n):
        with open(a.file, "rb") as f:
            f.seek((n - 1) * part_size)
            data = f.read(part_size)
        etags[n] = put_part(url_for(n), data)
        with lock:
            done[0] += 1
            mb = min(done[0] * part_size, size) / 1e6
            print(f"\r  uploaded {done[0]}/{count} parts  {mb:8.1f} MB  {mb / max(time.time() - t0, 1e-6):6.1f} MB/s",
                  end="", flush=True)

    with ThreadPoolExecutor(max_workers=a.parallel) as pool:
        list(pool.map(upload, range(1, count + 1)))
    print()

    res = call(a.base, "POST", f"/api/videos/{vid}/upload/complete", token,
               {"parts": [{"partNumber": n, "eTag": etags[n]} for n in sorted(etags)]})
    print("complete ->", res["status"])
    if a.no_wait:
        print(vid)
        return

    last = None
    while True:
        v = call(a.base, "GET", f"/api/videos/{vid}", token)
        state = (v["status"], v["progress"])
        if state != last:
            print(f"  status={v['status']} progress={v['progress']}%" + (f" error={v['error']}" if v.get("error") else ""))
            last = state
        if v["status"] in ("READY", "FAILED"):
            break
        time.sleep(2)

    if v["status"] == "READY":
        pb = call(a.base, "GET", f"/api/videos/{vid}/playback", token)
        print("renditions:", [(r["name"], r["resolution"], r["bandwidth"]) for r in pb["renditions"]])
        print("master:", a.base + pb["url"])
    print(vid)


if __name__ == "__main__":
    main()
