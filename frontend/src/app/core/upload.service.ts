import { Injectable, computed, inject, signal } from '@angular/core';
import { ApiService, apiError } from './api.service';
import { AuthService } from './auth.service';
import { PartUrl, ResumeResponse, StatusEvent } from './models';
import { StatusStreamService } from './status-stream.service';
import {
  MAX_ATTEMPTS, PARALLELISM, RateEstimator, backoffMs, fingerprintOf, missingParts, partLength, partRange,
} from './upload-math';

export type UploadPhase = 'idle' | 'preparing' | 'uploading' | 'paused' | 'completing' | 'finished' | 'failed';
export type PauseReason = 'user' | 'offline';

/** What survives a page refresh: enough to find the multipart upload again. */
export interface StoredSession {
  videoId: string;
  uploadId: string;
  fingerprint: string;
  owner: string;
  filename: string;
  title: string;
  sizeBytes: number;
  createdAt: number;
}

const SESSIONS_KEY = 'video-demo.upload-sessions';
/** Refresh a presigned URL when it has less than this left. */
const URL_SAFETY_MS = 30_000;
const URL_BATCH = 50;

class AbortedError extends Error {}
class HttpStatusError extends Error {
  constructor(readonly status: number) {
    super(`HTTP ${status}`);
  }
}
class FatalUploadError extends Error {}

interface UrlEntry { url: string; expiresAt: number; }

/**
 * Browser-side resumable multipart uploader.
 *
 * The bytes go straight from the browser to object storage (presigned PUTs through nginx /storage);
 * the API is only asked for URLs, for ListParts-based reconciliation and to complete the upload.
 * It is an app-wide singleton, so an upload keeps running while the user navigates between pages.
 */
@Injectable({ providedIn: 'root' })
export class UploadService {
  private readonly api = inject(ApiService);
  private readonly auth = inject(AuthService);
  private readonly sse = inject(StatusStreamService);

  // ---- observable state ---------------------------------------------------------------------
  readonly phase = signal<UploadPhase>('idle');
  readonly pauseReason = signal<PauseReason | null>(null);
  readonly fileName = signal('');
  readonly videoId = signal<string | null>(null);
  readonly partCount = signal(0);
  readonly partsDone = signal(0);
  readonly bytesUploaded = signal(0);
  readonly totalBytes = signal(0);
  readonly speedBps = signal(0);
  readonly etaSeconds = signal<number | null>(null);
  readonly activeParts = signal<number[]>([]);
  readonly error = signal<string | null>(null);
  readonly notice = signal<string | null>(null);
  readonly videoStatus = signal<StatusEvent | null>(null);
  readonly sessions = signal<StoredSession[]>(this.readSessions());

  readonly percent = computed(() => {
    const total = this.totalBytes();
    return total > 0 ? Math.min(100, (this.bytesUploaded() / total) * 100) : 0;
  });
  readonly busy = computed(() => ['preparing', 'uploading', 'paused', 'completing'].includes(this.phase()));
  /** Unfinished uploads of the current user (other than the one in progress): drives the "re-select file" banner. */
  readonly resumable = computed(() => {
    const user = this.auth.username();
    const active = this.videoId();
    return this.sessions().filter((s) => s.owner === user && s.videoId !== active);
  });

  // ---- internal state -------------------------------------------------------------------------
  private file: File | null = null;
  private fingerprint = '';
  private partSize = 0;
  private done = new Map<number, { etag: string | null; size: number }>();
  private doneBytes = 0;
  private inflight = new Map<number, number>();
  private urls = new Map<number, UrlEntry>();
  private urlChain: Promise<void> = Promise.resolve();
  private abort = new AbortController();
  private runId = 0;
  private ticker: ReturnType<typeof setInterval> | null = null;
  private readonly rate = new RateEstimator();
  private stopStatusWatch: (() => void) | null = null;

  constructor() {
    window.addEventListener('offline', () => this.onOffline());
    window.addEventListener('online', () => this.onOnline());
  }

  // ======================================================================================
  // public API
  // ======================================================================================

  /** True if re-selecting a file with this fingerprint would resume an earlier upload. */
  findSession(file: File): StoredSession | undefined {
    const fp = fingerprintOf(file);
    const user = this.auth.username();
    return this.sessions().find((s) => s.fingerprint === fp && s.owner === user);
  }

  /** Starts a new upload, or - if the same file was uploaded partially before - resumes it. */
  async begin(file: File, title: string): Promise<void> {
    if (this.busy()) return;
    this.resetForNewUpload();
    this.file = file;
    this.fingerprint = fingerprintOf(file);
    this.fileName.set(file.name);
    this.totalBytes.set(file.size);
    this.phase.set('preparing');

    try {
      const stored = this.findSession(file);
      if (stored && (await this.tryResumeStored(stored))) return;

      const init = await this.api.createUpload({
        title: title.trim() || file.name,
        filename: file.name,
        sizeBytes: file.size,
        contentType: file.type || 'application/octet-stream',
        fingerprint: this.fingerprint,
      });
      this.videoId.set(init.videoId);
      this.partSize = init.partSize;
      this.partCount.set(init.partCount);
      this.cacheUrls(init.parts, init.urlsExpireAt);
      this.saveSession({
        videoId: init.videoId, uploadId: init.uploadId, fingerprint: this.fingerprint,
        owner: this.auth.username() ?? '', filename: file.name, title: title.trim() || file.name,
        sizeBytes: file.size, createdAt: Date.now(),
      });
      await this.run();
    } catch (e) {
      this.fail(apiError(e).message);
    }
  }

  pause(reason: PauseReason = 'user'): void {
    const phase = this.phase();
    if (phase === 'paused') {
      // A manual pause "sticks": it must survive a later offline/online cycle.
      if (reason === 'user') this.pauseReason.set('user');
      return;
    }
    if (phase !== 'uploading') return;
    this.runId++;
    this.abort.abort(); // aborts in-flight XHRs and backoff sleeps
    this.stopTicker();
    this.inflight.clear();
    this.activeParts.set([]);
    this.syncProgress();
    this.speedBps.set(0);
    this.etaSeconds.set(null);
    this.pauseReason.set(reason);
    this.phase.set('paused');
    this.notice.set(reason === 'offline' ? 'Offline - upload paused, it will resume automatically.' : 'Paused.');
  }

  /** User pressed Resume (or auto-resume after reconnect). */
  async resume(): Promise<void> {
    if (this.phase() !== 'paused' && this.phase() !== 'failed') return;
    if (!this.videoId() || !this.file) return;
    if (!navigator.onLine) {
      this.pauseReason.set('offline');
      this.phase.set('paused');
      this.notice.set('Still offline - waiting for the connection.');
      return;
    }
    this.error.set(null);
    this.pauseReason.set(null);
    this.phase.set('preparing');
    this.notice.set('Checking which parts the server already has…');
    try {
      const info = await this.reconcile();
      if (!info.uploadActive) {
        await this.finishFromServerState(info);
        return;
      }
      await this.run();
    } catch (e) {
      const err = apiError(e);
      if (err.status === 0 || !navigator.onLine) {
        // network went away again while reconciling: stay paused
        this.pauseReason.set('offline');
        this.phase.set('paused');
        this.notice.set('Offline - upload paused, it will resume automatically.');
      } else {
        this.fail(err.message);
      }
    }
  }

  /** Aborts the multipart upload on the server and forgets the session. */
  async cancel(): Promise<void> {
    const id = this.videoId();
    this.runId++;
    this.abort.abort();
    this.stopTicker();
    if (id && this.phase() !== 'finished') {
      try { await this.api.abortUpload(id); } catch { /* already gone: fine */ }
      this.removeSession(id);
    }
    this.resetForNewUpload();
    this.phase.set('idle');
  }

  /** Discards a stored (not currently active) session, e.g. from the banner. */
  async discard(session: StoredSession): Promise<void> {
    try { await this.api.abortUpload(session.videoId); } catch { /* ignore */ }
    this.removeSession(session.videoId);
  }

  /** After finish/failure: go back to the empty form. */
  reset(): void {
    if (this.busy()) return;
    this.stopStatusWatch?.();
    this.stopStatusWatch = null;
    this.resetForNewUpload();
    this.phase.set('idle');
  }

  // ======================================================================================
  // connectivity
  // ======================================================================================

  private onOffline(): void {
    if (this.phase() === 'uploading') this.pause('offline');
  }

  private onOnline(): void {
    // Only auto-resume what the NETWORK paused; a manual pause stays paused.
    if (this.phase() === 'paused' && this.pauseReason() === 'offline') void this.resume();
  }

  // ======================================================================================
  // upload loop
  // ======================================================================================

  private async tryResumeStored(stored: StoredSession): Promise<boolean> {
    this.videoId.set(stored.videoId);
    try {
      const info = await this.reconcile();
      if (!info.uploadActive) {
        if (info.status === 'ABANDONED') {
          this.removeSession(stored.videoId);
          this.videoId.set(null);
          return false;
        }
        await this.finishFromServerState(info);
        return true;
      }
      this.notice.set(
        `Resuming: ${info.uploadedParts.length} of ${info.partCount} parts are already on the server - only the missing ones are sent.`);
      await this.run();
      return true;
    } catch (e) {
      const err = apiError(e);
      if (err.status === 404 || err.status === 409) {
        this.removeSession(stored.videoId); // upload no longer exists server-side: start over
        this.videoId.set(null);
        return false;
      }
      throw e;
    }
  }

  /** Replaces local knowledge with the server's ListParts view and fresh URLs for the missing parts. */
  private async reconcile(): Promise<ResumeResponse> {
    const id = this.videoId()!;
    const info = await this.api.resumeInfo(id);
    this.partSize = info.partSize;
    this.partCount.set(info.partCount);
    this.totalBytes.set(info.sizeBytes);
    if (!info.uploadActive) return info;

    this.done = new Map(info.uploadedParts.map((p) => [p.partNumber, { etag: p.eTag, size: p.size }]));
    this.doneBytes = [...this.done.values()].reduce((a, p) => a + p.size, 0);
    this.urls.clear();
    this.cacheUrls(info.parts, info.urlsExpireAt);
    this.inflight.clear();
    this.syncProgress();
    if (info.uploadId) {
      const s = this.sessions().find((x) => x.videoId === id);
      if (s && s.uploadId !== info.uploadId) this.saveSession({ ...s, uploadId: info.uploadId });
    }
    return info;
  }

  private async run(): Promise<void> {
    const runId = ++this.runId;
    this.abort = new AbortController();
    const signal = this.abort.signal;
    this.phase.set('uploading');
    this.pauseReason.set(null);
    this.error.set(null);
    this.syncProgress();
    this.rate.reset();
    this.startTicker();

    const queue = missingParts(this.partCount(), new Set(this.done.keys()));
    let next = 0;
    const state: { fatal: Error | null } = { fatal: null };

    const worker = async () => {
      while (!signal.aborted && !state.fatal) {
        const n = queue[next++];
        if (n === undefined) return;
        try {
          await this.uploadPart(n, signal);
        } catch (e) {
          if (e instanceof AbortedError || signal.aborted) return;
          state.fatal = e instanceof Error ? e : new Error(String(e));
          this.abort.abort(); // stop sibling workers
          return;
        }
      }
    };
    await Promise.all(Array.from({ length: Math.min(PARALLELISM, Math.max(queue.length, 1)) }, worker));

    if (runId !== this.runId) return; // paused/cancelled meanwhile: a newer run (or nobody) owns the state
    this.stopTicker();
    if (state.fatal) {
      this.fail(state.fatal.message);
      return;
    }
    if (this.done.size === this.partCount()) {
      await this.complete();
    }
  }

  private async uploadPart(n: number, signal: AbortSignal): Promise<void> {
    let failures = 0;
    let refreshes = 0;
    let url = await this.getUrl(n, signal);
    this.markActive(n, true);
    try {
      for (;;) {
        if (signal.aborted) throw new AbortedError();
        try {
          const etag = await this.putPart(n, url, signal);
          this.markDone(n, etag);
          return;
        } catch (e) {
          if (e instanceof AbortedError || signal.aborted) throw new AbortedError();
          this.inflight.delete(n);

          if (e instanceof HttpStatusError && e.status === 403 && refreshes < 3) {
            // Presigned URL expired (or was rejected): get a fresh one and retry straight away.
            refreshes++;
            this.notice.set(`Part ${n}: upload URL expired - fetching a fresh one…`);
            url = await this.getUrl(n, signal, url);
            continue;
          }
          if (!navigator.onLine) {
            this.pause('offline');
            throw new AbortedError();
          }
          failures++;
          const reason = e instanceof Error ? e.message : String(e);
          if (failures >= MAX_ATTEMPTS) {
            throw new FatalUploadError(`Part ${n} failed after ${MAX_ATTEMPTS} attempts (${reason}). The upload can be resumed.`);
          }
          const delay = backoffMs(failures);
          this.notice.set(`Part ${n} failed (${reason}); retry ${failures + 1}/${MAX_ATTEMPTS} in ${delay / 1000}s…`);
          await this.sleep(delay, signal);
        }
      }
    } finally {
      this.markActive(n, false);
    }
  }

  private putPart(n: number, url: string, signal: AbortSignal): Promise<string | null> {
    const file = this.file!;
    const { start, end } = partRange(n, this.partSize, file.size);
    const blob = file.slice(start, end); // lazy view: no copy, memory stays flat

    return new Promise<string | null>((resolve, reject) => {
      const xhr = new XMLHttpRequest();
      const onAbort = () => xhr.abort();
      signal.addEventListener('abort', onAbort, { once: true });
      const cleanup = () => signal.removeEventListener('abort', onAbort);

      xhr.open('PUT', url);
      xhr.timeout = 5 * 60_000;
      xhr.upload.onprogress = (e) => this.inflight.set(n, e.loaded);
      xhr.onload = () => {
        cleanup();
        if (xhr.status >= 200 && xhr.status < 300) resolve(xhr.getResponseHeader('ETag'));
        else reject(new HttpStatusError(xhr.status));
      };
      xhr.onerror = () => { cleanup(); reject(new Error('network error')); };
      xhr.ontimeout = () => { cleanup(); reject(new Error('timeout')); };
      xhr.onabort = () => { cleanup(); reject(new AbortedError()); };
      if (signal.aborted) { cleanup(); reject(new AbortedError()); return; }
      xhr.send(blob); // no extra headers: the signature covers only `host`
    });
  }

  private markDone(n: number, etag: string | null): void {
    const size = partLength(n, this.partSize, this.file!.size);
    if (!this.done.has(n)) this.doneBytes += size;
    this.done.set(n, { etag, size });
    this.inflight.delete(n);
    this.syncProgress();
  }

  private markActive(n: number, on: boolean): void {
    this.activeParts.update((a) => (on ? [...a, n] : a.filter((x) => x !== n)));
  }

  private async complete(): Promise<void> {
    this.phase.set('completing');
    this.notice.set('All parts uploaded - finalising…');
    const withEtags = [...this.done.entries()].sort((a, b) => a[0] - b[0]);
    const parts = withEtags.every(([, p]) => !!p.etag)
      ? withEtags.map(([partNumber, p]) => ({ partNumber, eTag: p.etag as string }))
      : null; // ETag not readable: let the server use ListParts
    const id = this.videoId()!;

    for (let attempt = 1; ; attempt++) {
      try {
        const video = await this.api.completeUpload(id, parts);
        this.removeSession(id);
        this.phase.set('finished');
        this.notice.set(null);
        this.videoStatus.set({ videoId: id, status: video.status, progress: video.progress });
        this.followStatus(id);
        return;
      } catch (e) {
        const err = apiError(e);
        if (err.status === 409 && err.code === 'UPLOAD_INCOMPLETE') {
          // The server is missing parts we thought were done: reconcile and send those again.
          const info = await this.reconcile();
          if (info.uploadActive) { await this.run(); return; }
        }
        if (err.status === 0 && attempt < MAX_ATTEMPTS) {
          await this.sleep(backoffMs(attempt), new AbortController().signal); // transient: complete is idempotent
          continue;
        }
        this.fail(err.message);
        return;
      }
    }
  }

  /** The multipart upload is already closed on the server: just follow the processing status. */
  private async finishFromServerState(info: ResumeResponse): Promise<void> {
    const id = this.videoId()!;
    this.removeSession(id);
    this.phase.set('finished');
    this.notice.set(info.status === 'FAILED' ? null : 'This upload was already completed - following its status.');
    this.videoStatus.set({ videoId: id, status: info.status, progress: 0 });
    this.followStatus(id);
  }

  private followStatus(id: string): void {
    this.stopStatusWatch?.();
    this.stopStatusWatch = this.sse.watch(id, (ev) => this.videoStatus.set(ev));
  }

  // ======================================================================================
  // presigned URLs
  // ======================================================================================

  private cacheUrls(parts: PartUrl[], expiresAt?: string): void {
    const exp = expiresAt ? Date.parse(expiresAt) : Date.now() + 10 * 60_000;
    for (const p of parts) this.urls.set(p.partNumber, { url: p.url, expiresAt: exp });
  }

  /**
   * URL for a part. Concurrent callers are serialised so four workers asking at once cause ONE request;
   * the request also pre-fetches URLs for the next pending parts (the first response only carries 20).
   *
   * @param staleUrl set after a 403: only refetch if the cached URL is still the one that was rejected
   */
  private getUrl(n: number, signal: AbortSignal, staleUrl?: string): Promise<string> {
    const fresh = () => {
      const e = this.urls.get(n);
      return e && e.expiresAt - Date.now() > URL_SAFETY_MS && e.url !== staleUrl ? e.url : null;
    };
    const cached = fresh();
    if (cached) return Promise.resolve(cached);

    const job = this.urlChain.then(async () => {
      if (signal.aborted) throw new AbortedError();
      const again = fresh();
      if (again) return again;
      const batch = [n];
      for (let m = n + 1; m <= this.partCount() && batch.length < URL_BATCH; m++) {
        const e = this.urls.get(m);
        if (!this.done.has(m) && (!e || e.expiresAt - Date.now() <= URL_SAFETY_MS)) batch.push(m);
      }
      const res = await this.api.partUrls(this.videoId()!, batch);
      this.cacheUrls(res.parts, res.expiresAt);
      const got = this.urls.get(n);
      if (!got) throw new Error(`The server returned no URL for part ${n}`);
      return got.url;
    });
    this.urlChain = job.then(() => undefined, () => undefined);
    return job;
  }

  // ======================================================================================
  // progress / ticker
  // ======================================================================================

  private currentBytes(): number {
    let inflight = 0;
    for (const v of this.inflight.values()) inflight += v;
    return this.doneBytes + inflight;
  }

  private syncProgress(): void {
    this.partsDone.set(this.done.size);
    this.bytesUploaded.set(this.currentBytes());
  }

  private startTicker(): void {
    this.stopTicker();
    this.ticker = setInterval(() => {
      const bytes = this.currentBytes();
      this.rate.sample(bytes, performance.now());
      this.bytesUploaded.set(bytes);
      this.speedBps.set(this.rate.speed);
      this.etaSeconds.set(this.rate.etaSeconds(Math.max(0, this.totalBytes() - bytes)));
    }, 400);
  }

  private stopTicker(): void {
    if (this.ticker) clearInterval(this.ticker);
    this.ticker = null;
  }

  private sleep(ms: number, signal: AbortSignal): Promise<void> {
    return new Promise((resolve, reject) => {
      if (signal.aborted) return reject(new AbortedError());
      const t = setTimeout(() => { signal.removeEventListener('abort', onAbort); resolve(); }, ms);
      const onAbort = () => { clearTimeout(t); reject(new AbortedError()); };
      signal.addEventListener('abort', onAbort, { once: true });
    });
  }

  // ======================================================================================
  // failure / reset / session storage
  // ======================================================================================

  private fail(message: string): void {
    this.stopTicker();
    this.inflight.clear();
    this.activeParts.set([]);
    this.speedBps.set(0);
    this.etaSeconds.set(null);
    this.error.set(message);
    this.notice.set(null);
    // keep the stored session: the user can resume (or re-select the file after a refresh)
    this.phase.set('failed');
  }

  private resetForNewUpload(): void {
    this.stopTicker();
    this.file = null;
    this.fingerprint = '';
    this.done = new Map();
    this.doneBytes = 0;
    this.inflight.clear();
    this.urls.clear();
    this.urlChain = Promise.resolve();
    this.videoId.set(null);
    this.fileName.set('');
    this.partCount.set(0);
    this.partsDone.set(0);
    this.bytesUploaded.set(0);
    this.totalBytes.set(0);
    this.speedBps.set(0);
    this.etaSeconds.set(null);
    this.activeParts.set([]);
    this.error.set(null);
    this.notice.set(null);
    this.pauseReason.set(null);
    this.videoStatus.set(null);
  }

  private readSessions(): StoredSession[] {
    try {
      const raw = localStorage.getItem(SESSIONS_KEY);
      return raw ? (JSON.parse(raw) as StoredSession[]) : [];
    } catch {
      return [];
    }
  }

  private writeSessions(list: StoredSession[]): void {
    this.sessions.set(list);
    try { localStorage.setItem(SESSIONS_KEY, JSON.stringify(list)); } catch { /* storage unavailable */ }
  }

  private saveSession(s: StoredSession): void {
    this.writeSessions([...this.sessions().filter((x) => x.videoId !== s.videoId), s]);
  }

  private removeSession(videoId: string): void {
    this.writeSessions(this.sessions().filter((x) => x.videoId !== videoId));
  }
}
