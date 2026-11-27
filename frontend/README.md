# Frontend (Angular 22, standalone + signals, zoneless)

| Path | What |
|---|---|
| `src/app/core/upload.service.ts` | Resumable multipart uploader: 10 MiB parts, 4 parallel XHR PUTs, retry 1/2/4/8 s (5 tries), pause/resume, auto-pause on `offline` / auto-resume on `online`, reconcile via `GET /upload` before every resume, 403 → fresh presigned URLs, localStorage session `{videoId, uploadId, fingerprint}` |
| `src/app/core/upload-math.ts` | Pure helpers (chunk ranges, backoff, fingerprint, smoothed speed/ETA) with unit tests |
| `src/app/core/status-stream.service.ts` | SSE over `fetch()` + `ReadableStream` (sends the `Authorization` header; reconnects with backoff) |
| `src/app/features/*` | `login`, `videos` (grid + live status), `upload`, `watch` (hls.js, quality selector, rendition + buffer readout) |
| `Dockerfile`, `nginx.conf` | multi-stage build → static files behind a small nginx (SPA fallback, immutable hashed assets, gzip) |
| `e2e/` | dev-only real-browser acceptance harness (puppeteer-core + system Chrome) |

```bash
npm install
npm start                 # ng serve on :4200, proxying /api and /hls to http://localhost:8080
npm test                  # Vitest unit tests (ng test)

# real-browser acceptance run against a running stack (needs google-chrome and sample videos)
../scripts/make-sample-video.sh -d 60 --size-mb 150 -o ../sample/e2e-a.mp4
../scripts/make-sample-video.sh -d 61 --size-mb 150 -o ../sample/e2e-b.mp4
../scripts/make-sample-video.sh -d 20 --size-mb 25  -o ../sample/e2e-g.mp4
cd e2e && npm install && BASE=http://localhost:8080 node run.mjs      # or: node run.mjs offline refresh
```

The edge nginx resolves the `frontend` upstream when it starts: after recreating the frontend container run
`docker compose restart nginx`.
