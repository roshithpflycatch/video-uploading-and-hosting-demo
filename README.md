# Self-hosted video upload + HLS streaming platform

A complete, runnable demo of a video platform that keeps the **control plane** and the **data plane** apart:

* **Control plane** – a Spring Boot API (`video-api`) that handles auth, metadata, upload orchestration, job
  creation, status and playback authorisation. **It never carries a video byte.**
* **Data plane** – the browser uploads 10 MiB chunks **directly to object storage** with presigned URLs; a separate
  worker (`transcoder`) turns the upload into fMP4 HLS with FFmpeg; **nginx** serves the segments (cached, behind
  signed links). Spring Boot is never in the segment path.

Everything runs locally in Docker. No cloud, no external services.

```bash
docker compose up --build        # then open http://localhost:8080   (admin/admin or user/user)
```

> The first build downloads Maven/npm dependencies and FFmpeg – allow a few minutes. See
> [Troubleshooting](#troubleshooting) if Docker Hub reports a pull-rate limit.
>
> **Other devices on your Wi-Fi** (phone, another laptop) can use it too – no configuration needed. The app shows the
> addresses in a bar at the bottom of every page. See [Using it from other devices](#using-it-from-other-devices-on-your-wi-fi).

---

## Contents

1. [Architecture](#architecture)
2. [Ports, users, layout](#ports-users-layout)
   · [Other devices on your Wi-Fi](#using-it-from-other-devices-on-your-wi-fi)
3. [How it works](#how-it-works)
4. [Try it](#try-it)
5. [Testing resume (offline / refresh)](#testing-resume-offline--refresh)
6. [Scaling workers & crash recovery](#scaling-workers--crash-recovery)
7. [Switching to AWS S3 / RabbitMQ](#switching-to-aws-s3--rabbitmq)
8. [Tests](#tests)
9. [API reference](#api-reference)
10. [Design decisions & deviations](#design-decisions--deviations)
11. [Troubleshooting](#troubleshooting)

---

## Architecture

```mermaid
flowchart LR
  subgraph Browser
    UI[Angular app<br/>hls.js player]
  end

  subgraph Edge["nginx :8080 (only published port)"]
    N_API["/api/*"]
    N_STO["/storage/raw/*<br/>PUT only, streamed"]
    N_HLS["/hls/{token}/{exp}/{id}/*<br/>secure_link + proxy_cache"]
    N_UI["/ (SPA)"]
  end

  subgraph Control plane
    API[video-api<br/>Spring Boot]
    PG[(PostgreSQL 16<br/>video / rendition / transcode_job)]
  end

  subgraph Data plane
    S3[(S3 API<br/>buckets: raw, hls — both private)]
    TR["transcoder ×N<br/>Spring Boot + FFmpeg"]
  end

  UI -- "REST + SSE (JWT)" --> N_API --> API
  API <--> PG
  API -- "CreateMultipart / ListParts / Complete<br/>(+ presigns URLs locally)" --> S3
  UI -- "PUT chunk (presigned)" --> N_STO --> S3
  TR -- "SELECT … FOR UPDATE SKIP LOCKED" --> PG
  TR -- "download raw, upload HLS" --> S3
  UI -- "GET playlists/segments" --> N_HLS -- "SigV4 (njs)" --> S3
  UI --> N_UI
```

### Upload (control plane hands out permission, data plane moves bytes)

```mermaid
sequenceDiagram
  autonumber
  participant B as Browser
  participant N as nginx
  participant A as video-api
  participant S as S3 (raw)
  participant D as PostgreSQL

  B->>N: POST /api/videos {title,size,fingerprint}
  N->>A: (proxied)
  A->>S: CreateMultipartUpload
  A->>D: INSERT video (INITIATED)
  A-->>B: videoId, uploadId, partSize, presigned URLs (first 20 parts)
  par 4 parallel chunks
    B->>N: PUT /storage/raw/<id>/source.mp4?partNumber=n&X-Amz-Signature=…
    N->>S: PUT (Host unchanged, body streamed)
    S-->>B: 200 + ETag
  end
  Note over B,A: refresh / offline? → GET /upload (ListParts) → only missing parts are re-sent
  B->>A: POST /upload/complete {parts:[{n,etag}]}
  A->>S: ListParts (verify) + CompleteMultipartUpload
  A->>D: UPDATE video=UPLOADED + INSERT transcode_job  (ONE transaction)
```

### Transcoding & playback

```mermaid
sequenceDiagram
  autonumber
  participant T as transcoder
  participant D as PostgreSQL
  participant S as S3
  participant B as Browser
  participant A as video-api
  participant N as nginx

  loop every 2 s
    T->>D: SELECT … FROM transcode_job … FOR UPDATE SKIP LOCKED
  end
  T->>S: download raw/<id>/source.*
  T->>T: ffprobe, ffmpeg → 360p/720p/1080p fMP4 (6 s segments)
  T->>S: upload hls/<id>/v1/** , thumbnail.jpg
  T->>D: video READY + renditions (one transaction)
  D-->>A: (SSE poller sees status/progress)
  A-->>B: SSE event status=READY
  B->>A: GET /api/videos/<id>/playback
  A-->>B: /hls/<token>/<expires>/<id>/v1/master.m3u8
  B->>N: GET playlist + segments (token is in the PATH)
  N->>N: secure_link check → proxy_cache → (miss) S3 with SigV4 via njs
```

---

## Ports, users, layout

| What | Where | Notes |
|---|---|---|
| **App (everything)** | http://localhost:8080 | The only port the browser needs: UI, `/api`, `/storage`, `/hls`. Bound to `0.0.0.0`, so it is also reachable from your LAN |
| Storage debug UI | http://localhost:9001/buckets/ | SeaweedFS filer browser, bound to `127.0.0.1` only. Stand-in for the "MinIO console 9001" |
| PostgreSQL / S3 / API / transcoder | *(not published)* | Reachable only inside the Compose network |

| Demo user | Password | Sees |
|---|---|---|
| `user` | `user` | only their own videos |
| `admin` | `admin` | all videos |

```
video-api/     Spring Boot 3.5 · Java 21 · Maven — controller / service / repository / storage / queue / security
transcoder/    Spring Boot 3.5 · Java 21 · FFmpeg — queue / ffmpeg / storage / service
frontend/      Angular 22 (standalone, signals) — login, list, upload (chunked, resumable), player (hls.js)
  e2e/         dev-only real-browser test harness (puppeteer-core + your Chrome) — not part of the image
nginx/         edge proxy: nginx.conf, templates/default.conf.template, snippets/, njs/s3_sign.js
infra/         SeaweedFS entrypoint + bucket-init script
scripts/       make-sample-video.sh · upload_cli.py · smoke-test.sh · test.sh
docker-compose.yml   .env.example
```

Compose services: `postgres`, `s3` (+ one-shot `s3-init` that creates the buckets), `video-api`, `transcoder`
(scalable), `frontend` (static Angular build in its own tiny nginx), `nginx` (edge), and a one-shot `host-info` helper
that lists the computer's LAN addresses for the UI. Startup order is enforced with
health checks and `depends_on: condition: service_healthy` / `service_completed_successfully`.

---

## Using it from other devices on your Wi-Fi

Port 8080 is published on all interfaces (`0.0.0.0`), so any device on the same network can open
`http://<this-computer's-LAN-IP>:8080` – and everything works from there, including uploads, resume and playback.

**The app shows you the address**: a bar at the bottom of every page (login page included) lists the URLs other devices
should use, each with a **Copy** button, e.g. `http://192.168.0.15:8080`.

How that works, and why no configuration is needed:
* The API runs inside a container and cannot see the host's LAN IPs. A tiny one-shot container, `host-info`, runs on the
  **host network**, reads the host's addresses (ignoring Docker's own bridges) and writes them to a shared volume;
  `video-api` serves them on the public endpoint `GET /api/info`. This is **Linux-only**; on Docker Desktop
  (macOS/Windows) it cannot see your real LAN address, so set it yourself: `HOST_IPS=192.168.1.20` in `.env`.
* Presigned upload URLs are signed for **whichever address the browser used** (`PUBLIC_BASE_URL=auto`, the default; the
  API reads nginx's `X-Forwarded-Host`). Visiting via `localhost`, `192.168.x.x` or a hostname all just work. (A
  `localhost`-signed URL would make a phone upload to *itself*.)
* HLS playback URLs are path-only (`/hls/<token>/…`), so they follow the address automatically as well.

If another device cannot connect:
* **Same network?** Guest Wi-Fi networks and some routers ("AP/client isolation") block device-to-device traffic.
* **Firewall:** allow the port on this computer, e.g. `sudo ufw allow 8080/tcp` (Ubuntu) – check with `ss -ltn | grep 8080`.
* **The IP changed** (DHCP)? Run `docker compose up -d` again so `host-info` re-detects it.
* Plain HTTP on a LAN address is fine for this demo; browsers only restrict a few APIs (e.g. clipboard) to HTTPS, and the
  app has fallbacks for them.

---

## How it works

### Part-size maths
Part size is **10 MiB** (S3 minimum 5 MiB, maximum 10,000 parts → up to ~97 GiB; the API additionally caps files at
50 GiB, configurable). Presigned URLs live **15 minutes**. The API returns URLs for the first 20 parts; the client asks
for more with `POST /parts/urls` and gets fresh ones on `403`.

### Why presigned URLs work through nginx
SigV4 signs the `Host` header and the request path. Therefore:
* nginx forwards `Host` **unchanged** (`proxy_set_header Host $http_host`), and `video-api` presigns with a **separate
  S3 presigner** configured with the browser-facing origin. By default (`PUBLIC_BASE_URL=auto`) that is the origin of the
  current request (from `X-Forwarded-Host`/`-Proto`), with one cached presigner per origin; a fixed
  `PUBLIC_BASE_URL=https://video.example.com` is only needed if a proxy in front hides the original host.
* The browser calls `/storage/raw/...` but the S3 server must see `/raw/...`. SigV4 signs the path the S3 server
  *receives*, so the `/storage` prefix is **inserted after signing** and stripped by nginx (`rewrite`). Signing with
  the prefix included would produce a signature over a path nginx never forwards.
* `ETag` is exposed (`Access-Control-Expose-Headers`) – the client needs it to complete the upload.
* `/storage/` only allows `PUT`/`OPTIONS` and only for the `raw` bucket; there is no way to read anything through it.

### Resumable uploads
`GET /api/videos/{id}/upload` calls `ListParts` and returns the parts S3 really has (a part with the wrong size counts
as missing) plus fresh URLs for the missing ones. The browser reconciles with this endpoint on every resume (manual,
`online` event, or after a page refresh), so a part that finished on S3 but whose response was lost is never re-sent.
`POST /upload/complete` is **idempotent** (row lock + status check) and also recovers from the crash window where S3
completed but the DB commit did not.

### Job queue (`transcode_job`)
* Claim: `SELECT … FOR UPDATE SKIP LOCKED` in a short transaction → `RUNNING`, attempts+1. Concurrent replicas skip rows
  another transaction holds, so a job can never be claimed twice.
* **Lease / heartbeat:** a running job updates `locked_at` + `progress` every 5 s. A `RUNNING` job whose heartbeat is
  older than 45 s (`TRANSCODER_LEASE`) is treated as orphaned and claimed again – this is the crash-recovery path.
* A worker that lost its lease (stalled, or the video was deleted) stops FFmpeg and cannot complete the job
  (`complete()` is guarded by `locked_by` + `attempts`).
* Retries: 3 attempts, backoff 15 s → 60 s, then `FAILED` with `last_error` saved. Unreadable media fails immediately.
* Graceful shutdown (`docker compose stop/restart`) kills FFmpeg and hands the job straight back without consuming an
  attempt.
* Concurrency per container: `TRANSCODER_CONCURRENCY` (default: CPU cores / 2).

### FFmpeg output (`hls/<videoId>/v1/`)
One FFmpeg process decodes once and writes every rendition: 6-second **fMP4** segments, VOD playlists, a master
playlist, ladder **360p 800k / 720p 2800k / 1080p 5000k** (renditions taller than the source are skipped – a source
smaller than 360p gets one rendition at its own size). All renditions share one fixed keyframe interval
(`-g = -keyint_min = fps × 6`, `-sc_threshold 0`) so segment boundaries align for glitch-free switching.
`thumbnail.jpg` is generated too. Re-running a job deletes and rewrites only its own `v1/` prefix.

### Playback authorisation (nginx `secure_link`)
`GET /api/videos/{id}/playback` returns e.g. `/hls/<token>/<expires>/<videoId>/v1/master.m3u8` with
`token = base64url(md5("<expires>/hls/<videoId>/ <secret>"))`. The secret (`HLS_SIGNING_SECRET`) is shared with nginx
through an environment variable. The token covers the whole directory `/hls/<videoId>/`, so one token authorises master,
rendition playlists, init segments, media segments and the thumbnail. The expiry is
`max(2 h, 3 × duration + 30 min)` – always longer than the video.

The token lives in the **path, not the query string**, deliberately: relative URIs inside HLS playlists are resolved
against the playlist URL *without* its query string, so a query token would be lost on every segment request. In the
path it is inherited automatically (this also works with Safari's native HLS).

nginx then: validates the token (`403` if missing/wrong/expired) → looks in `proxy_cache` (key = `videoId/path`, **not**
the token, so all viewers share one copy; segments cached ~1 year as immutable, playlists 5 s) → on a miss fetches from
the **private** `hls` bucket by signing the request itself (SigV4 implemented in njs, `nginx/njs/s3_sign.js`).
Playlists are gzipped; segments are not.

### Cleanup (`video-api`, every minute)
* uploads untouched for 24 h (`UPLOAD_ABANDON_AFTER`) → multipart aborted, status `ABANDONED`;
* raw files are deleted 7 days (`RAW_RETENTION`) after `READY`;
* the raw file of a `FAILED` video is **never** deleted.

---

## Try it

```bash
docker compose up --build

# a ~2 minute 1080p test video (uses ffmpeg from the transcoder image if you have none locally)
scripts/make-sample-video.sh                      # -> sample/sample-120s.mp4
scripts/make-sample-video.sh --size-mb 1150       # a real, playable ~1.1 GB file for big-upload tests

# upload from the command line using exactly the browser's protocol (parallel presigned PUTs)
scripts/upload_cli.py sample/sample-120s.mp4

# end-to-end acceptance checks against the running stack (upload → READY → signed playback → 403 cases)
scripts/smoke-test.sh
```

Or just use the UI at http://localhost:8080.

### Is the API really out of the data path?
Upload a 1 GB+ file and compare network counters:

```bash
docker stats --no-stream --format '{{.Name}}: net {{.NetIO}}  mem {{.MemUsage}}' \
  video-platform-video-api-1 video-platform-nginx-1 video-platform-s3-1
```
Measured here: after two 1.15 GB CLI uploads `video-api` had received **201 kB in total** versus `nginx` **1.18 GB** and
the object store **1.28 GB**. A third 1.15 GB upload through the real browser UI (113 parts, 7.7 s on loopback) cost the
API **84 kB in / 116 kB out** while nginx moved 1.18 GB; API memory stayed flat (305 MiB before, 267–307 MiB during; the
container is capped at 768 MiB, which a 1 GB pass-through could not survive). To reproduce it in a browser:
`cd frontend/e2e && npm install && node big-upload.mjs ../../sample/big-1150mb.mp4`.

---

## Testing resume (offline / refresh)

Use a file big enough to give you time (`scripts/make-sample-video.sh --size-mb 300`), and throttle the network in
DevTools (e.g. *Fast 3G*) so the upload takes a while.

**Offline mid-upload**
1. Open http://localhost:8080 → log in → *Upload* → pick the file → *Start*.
2. DevTools → *Network* tab → set throttling to **Offline** (or toggle the OS network).
   The UI shows *paused – offline*; in-flight chunks are aborted.
3. Set throttling back to *No throttling*. The upload resumes automatically. In the Network tab filter on `partNumber`:
   every part number that already returned `200` is **not** PUT again – only the missing ones are sent.

**Refresh mid-upload**
1. Start an upload, wait until ~40 % is done, press **F5**.
2. Open *Upload*. A banner says an unfinished upload was found; **select the same file again**. The app matches the
   fingerprint (`name + size + lastModified`), calls `GET /api/videos/{id}/upload` and sends only the missing parts.

(The session `{videoId, uploadId, fingerprint}` is kept in `localStorage`.)

**Automated:** `frontend/e2e/run.mjs` drives the real UI in headless Chrome over the DevTools protocol and *counts the
presigned PUTs per part number* in the browser (needs `google-chrome`, the running stack, and sample files – see the
header of the script):

```bash
scripts/make-sample-video.sh -d 60 --size-mb 150 -o sample/e2e-a.mp4   # also e2e-b.mp4 (same), e2e-g.mp4 (-d 20 --size-mb 25)
cd frontend/e2e && npm install && node run.mjs
```
Result of the full runs (29/29 on `localhost`; then the 35-check version against `http://192.168.0.15:8080`, a Wi-Fi address,
34/35 – the one miss was a timing race in the new Copy-button check, since fixed and re-run 5/5): after going offline mid-upload the UI showed *paused (offline)*, sent no PUTs while
offline, resumed by itself on `online`, and **every part that had completed (1–4) was PUT exactly once**; the four parts that
were in flight were aborted and re-sent (19 PUTs for 15 parts, `/upload/complete` called once). After a refresh the
server reported 4 uploaded / 11 missing and the browser sent exactly those 11 – none outside the missing set. A forced 403
on one part triggered `POST /parts/urls {"partNumbers":[2]}` and the retry succeeded. Also covered: SSE status
(`UPLOADED → PROCESSING 0…83 % → READY` without reload), the player (plays, Auto/360p/720p/1080p selector, switching changes
the level that is actually playing, buffer length updates), per-owner visibility, and the network-address bar (shown on the
login page and after signing in, matches `/api/info`, Copy works on plain HTTP). Screenshots land in
`sample/screenshots/`.

---

## Scaling workers & crash recovery

```bash
docker compose up -d --scale transcoder=3        # three replicas, no double processing
TRANSCODER_CONCURRENCY=1 docker compose up -d --scale transcoder=3   # one FFmpeg per replica, easy to watch
docker compose exec postgres psql -U video -d video -c \
  "select id, status, attempts, progress, locked_by from transcode_job order by id desc limit 10"
```

Kill a worker mid-job – the job is retried once its lease (45 s) expires:

```bash
docker kill video-platform-transcoder-1          # SIGKILL: no chance to clean up
docker compose up -d transcoder                  # or let another replica pick it up
# job stays RUNNING for ≤45 s, then is re-claimed with attempts=2 and restarts from 0 %
```

---

## Switching to AWS S3 / RabbitMQ

### S3 (storage adapter is selected and configured purely by environment)
`video-api` and `transcoder` only use the **S3 API** (AWS SDK v2). For real AWS S3 put this in `.env`/Compose and give
both services real credentials:

| Variable | MinIO / SeaweedFS (default) | AWS S3 |
|---|---|---|
| `S3_ENDPOINT` | `http://s3:8333` | *(empty)* |
| `S3_PUBLIC_ENDPOINT` (video-api) | `${PUBLIC_BASE_URL}` | *(empty)* – browsers upload straight to AWS |
| `S3_PUBLIC_PATH_PREFIX` (video-api) | `/storage` | *(empty)* |
| `S3_PATH_STYLE` | `true` | `false` |
| `S3_REGION`, `S3_ACCESS_KEY`, `S3_SECRET_KEY`, `S3_RAW_BUCKET`, `S3_HLS_BUCKET` | demo values | yours |

With AWS the browser PUTs to `*.amazonaws.com`, so the `raw` bucket needs a CORS rule allowing `PUT` from your origin and
exposing `ETag`. Notes (not exercised in this repo, which only ran against SeaweedFS):
* The edge nginx upstream for `/hls` is plain HTTP with start-up DNS resolution. Serving the `hls` bucket from AWS needs
  TLS + a `resolver` in `nginx/templates/default.conf.template` – or put CloudFront in front of the bucket instead.
* The `s3`, `s3-init` services can then be removed from Compose.

### RabbitMQ (queue adapter)
Both sides hide the queue behind a port: `video-api` `queue.JobPublisher` (selected by `app.queue.type` /
`QUEUE_TYPE`, today only `db`) and `transcoder` `queue.JobQueue`. To use RabbitMQ implement those two interfaces
(publisher + consumer; use a transactional outbox if you want to keep "UPLOADED and job exists" atomic), annotate them
with `@ConditionalOnProperty(app.queue.type=rabbitmq)` and set `QUEUE_TYPE=rabbitmq`. Be aware that *this is not
config-only*: the adapter classes are not included, only the seams and the selector are.

---

## Tests

```bash
scripts/test.sh              # everything (needs only Docker; or a local JDK 21 + Maven)
scripts/test.sh transcoder   # one module
```

| Module | Unit tests (`*Test`) | Testcontainers integration tests (`*IT`) |
|---|---|---|
| `video-api` (67 unit) | upload orchestration (part maths, idempotent complete, resume reconciliation, ownership), playback TTL, cleanup rules (24 h abandon, 7-day raw delete, FAILED never), HLS token vs an independently computed vector, presigned-URL shape (no SDK checksum params, `/storage` prefix after signing) | `UploadFlowIT` (7): init → presigned PUTs straight to a real, authenticating S3 server → resume → complete → **exactly one `transcode_job` in the same transaction**; forged/swapped signatures rejected by S3; abort; ownership; error JSON shape; browser `Origin` judged by the forwarded host (localhost, LAN IP and domain accepted; other sites blocked) |
| `transcoder` (26 unit) | ladder planning (skip renditions above source, portrait, even dims), FFmpeg command (fixed GOP, 6 s fMP4, audio/no audio), ffprobe + master playlist + progress parsing | `DbJobQueueIT` (12): **two workers drain 200 jobs with zero overlap**, rows locked by another transaction are *skipped, not waited for*, lease expiry re-claim, attempt cap, backoff 15 s/60 s → FAILED, stale worker cannot heartbeat/complete, release |

The transcoder integration test applies **video-api's Flyway migrations** (single source of truth for the schema).

Frontend: 14 Vitest unit tests for the pure logic (chunk planning, backoff schedule, fingerprint, ETA smoothing, SSE parser)
via `cd frontend && npm test`, plus the real-browser suite described above. Beyond automated tests, the stack was also
verified live: 1 GB+ uploads (CLI and browser), `scripts/smoke-test.sh` (20 checks), a `SIGKILL` of the transcoder mid-job
(re-claimed after the 45 s lease as attempt 2), a graceful `docker compose stop` mid-job (job released immediately with
no attempt consumed), and `--scale transcoder=3` with nine simultaneous jobs (3/3/3, every job claimed exactly once).

---

## API reference

All under `/api`, JWT bearer auth except login. Errors are always
`{timestamp,status,error,code,message,path,details}`.

| Method & path | Purpose |
|---|---|
| `POST /auth/login` | `{username,password}` → `{accessToken,…}` |
| `POST /videos` | create video + `CreateMultipartUpload` → `{videoId,uploadId,partSize,partCount,parts:[{partNumber,url}]}` |
| `POST /videos/{id}/parts/urls` | `{partNumbers:[…]}` → fresh presigned URLs (≤200) |
| `GET /videos/{id}/upload` | **resume**: `ListParts` → uploaded parts, missing parts, URLs for missing parts |
| `POST /videos/{id}/upload/complete` | `CompleteMultipartUpload`, set `UPLOADED`, insert job – idempotent, one transaction |
| `DELETE /videos/{id}/upload` | `AbortMultipartUpload` |
| `GET /videos?page=&size=` | paged list (own videos; admin: all) |
| `GET /videos/{id}` | metadata + status + progress + renditions + signed thumbnail URL |
| `GET /videos/{id}/events` | SSE: `event: status` `{videoId,status,progress,error}` |
| `GET /videos/{id}/playback` | signed `master.m3u8` URL for nginx `secure_link` |
| `DELETE /videos/{id}` | delete rows + raw + `hls/<id>/` (409 while PROCESSING) |

Status flow: `INITIATED → UPLOADING → UPLOADED → PROCESSING → READY | FAILED | ABANDONED`.
(`UPLOADING` is entered when the server first sees upload activity – a resume/URL-refresh call – because the API
deliberately does not see the part PUTs themselves.)

---

## Design decisions & deviations

* **SeaweedFS instead of MinIO.** The MinIO images are not available any more (`minio/minio` on Docker Hub answers
  *denied*, quay.io has no tags), so – as allowed by the brief – the S3 service is SeaweedFS (`chrislusf/seaweedfs`,
  pinned to `4.09`). Application code depends only on the S3 API; the init container uses the AWS CLI for the same
  reason. The storage debug UI is SeaweedFS's filer on `127.0.0.1:9001`.
* **Both buckets are really private** (no anonymous identity). nginx reaches `hls` with its own SigV4 signature (njs),
  after `secure_link` authorised the viewer; the S3 port is not published.
* **Token in the URL path** (not a query string) – see *Playback authorisation*.
* **`/storage` prefix added after signing** – see *Why presigned URLs work through nginx*.
* **`frontend` is its own container** (static build in a small nginx) behind the edge nginx, so "only nginx is exposed"
  holds and the edge config stays independent of the SPA.
* **Same-origin is judged by the forwarded host.** Browsers send `Origin` on same-origin POST/PUT/DELETE; behind a
  proxy Spring must know the real host:port or it answers `Invalid CORS request`. nginx therefore forwards
  `X-Forwarded-Host` (and keeps an upstream `X-Forwarded-Proto`); a fixed `PUBLIC_BASE_URL` is additionally allowed, and
  `CORS_ALLOWED_ORIGINS` adds extras (e.g. `ng serve` on :4200).
  (This was found by the real-browser suite – `curl` sends no `Origin` and could not see it.)
* **SSE client uses `fetch`**, not `EventSource`, because `EventSource` cannot send the `Authorization` header.
* **Not verified here:** Safari's native HLS, Windows/macOS Docker hosts, real AWS S3, and what the player does when the
  playback token itself expires mid-session (the code re-requests `/playback` on a fatal 403, untested).
* **Cached HLS objects live for a year.** If you ever re-transcode a published video, bump `transcoder.output-version`
  (`v1` → `v2`). Deleting a video does not purge nginx's cache; tokens expire on their own.
* Demo-grade security: HTTP only, secrets have local defaults (`.env.example`) – change them for anything real.
* Single-node: one PostgreSQL, one S3 server. The video-api is single-instance (the SSE hub is in-memory).

## Troubleshooting

* **`toomanyrequests` / `429` from Docker Hub while building.** Anonymous pulls are rate-limited per IP. A full build
  pulls ~9 base images; wait for the window to reset or `docker login`.
* **`SignatureDoesNotMatch` / `403` on part uploads.** The URL's host must equal the address in the browser. That is
  automatic with the default `PUBLIC_BASE_URL=auto`; if you pinned `PUBLIC_BASE_URL` in `.env`, it must match exactly
  how you open the app – or remove it.
* **The "Open on other devices" bar says the address was not detected.** You are probably not on a Linux Docker engine;
  set `HOST_IPS=<your LAN IP>` in `.env`. See [Using it from other devices](#using-it-from-other-devices-on-your-wi-fi).
* **Port 8080 is taken.** Set `NGINX_PORT=8081` in `.env`.
* **Reset everything:** `docker compose down -v` (removes the database and stored media).
* **Logs:** `docker compose logs -f transcoder` shows claims, FFmpeg progress and retries.
