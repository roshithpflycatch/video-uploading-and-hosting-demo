import { Component, DestroyRef, OnInit, inject, signal } from '@angular/core';
import { RouterLink } from '@angular/router';
import { ApiService, apiError } from '../../core/api.service';
import { AuthService } from '../../core/auth.service';
import { formatBytes, formatDuration } from '../../core/format';
import { Page, StatusEvent, Video, isTerminal } from '../../core/models';
import { StatusStreamService } from '../../core/status-stream.service';

/** Don't open more than this many SSE streams from the list page. */
const MAX_STREAMS = 12;

@Component({
  selector: 'app-videos',
  imports: [RouterLink],
  template: `
    <div class="btn-row" style="justify-content:space-between;margin-bottom:1rem">
      <h1 style="margin:0">{{ auth.isAdmin() ? 'All videos' : 'My videos' }}</h1>
      <a class="btn btn-primary" routerLink="/upload" data-testid="new-upload">⬆ Upload video</a>
    </div>

    @if (error()) { <div class="alert alert-error" role="alert">{{ error() }}</div> }

    @if (loading() && !page()) {
      <p class="muted">Loading…</p>
    } @else if (page(); as p) {
      @if (p.items.length === 0) {
        <div class="card" data-testid="empty">
          <p style="margin:0">No videos yet. <a routerLink="/upload">Upload your first one.</a></p>
        </div>
      } @else {
        <div class="grid" data-testid="video-grid">
          @for (v of p.items; track v.id) {
            <article class="vcard" [attr.data-testid]="'video-' + v.id" [attr.data-status]="v.status">
              <div class="thumb">
                @if (v.thumbnailUrl) {
                  <a [routerLink]="['/watch', v.id]">
                    <img [src]="v.thumbnailUrl" [alt]="v.title" loading="lazy">
                  </a>
                  @if (v.durationSec) { <span class="dur">{{ fmtDuration(v.durationSec) }}</span> }
                } @else {
                  <span>{{ placeholder(v) }}</span>
                }
              </div>
              <div class="vbody">
                <div class="vtitle" [title]="v.title">{{ v.title }}</div>
                <div class="vmeta">
                  <span class="chip" [class]="'chip chip-' + v.status" data-testid="status">{{ label(v) }}</span>
                  <span class="muted small">{{ fmtBytes(v.sizeBytes) }}</span>
                </div>
                @if (v.status === 'PROCESSING' || v.status === 'UPLOADED') {
                  <div class="progress processing" [class.indeterminate]="v.progress === 0">
                    <span [style.width.%]="v.progress"></span>
                  </div>
                }
                @if (v.error && v.status !== 'READY') {
                  <div class="small" style="color:var(--danger)" [title]="v.error">{{ firstLine(v.error) }}</div>
                }
                @if (auth.isAdmin()) { <div class="muted small">owner: {{ v.owner }}</div> }
                <div class="vactions">
                  @if (v.status === 'READY') {
                    <a class="btn btn-sm btn-primary" [routerLink]="['/watch', v.id]" data-testid="watch">▶ Watch</a>
                  }
                  <button class="btn btn-sm btn-danger" (click)="remove(v)" [disabled]="v.status === 'PROCESSING'"
                          data-testid="delete">Delete</button>
                </div>
              </div>
            </article>
          }
        </div>
        @if (p.totalPages > 1) {
          <div class="pager">
            <button class="btn btn-sm" (click)="load(p.page - 1)" [disabled]="p.page === 0">‹ Prev</button>
            <span class="muted">Page {{ p.page + 1 }} / {{ p.totalPages }}</span>
            <button class="btn btn-sm" (click)="load(p.page + 1)" [disabled]="p.page + 1 >= p.totalPages">Next ›</button>
          </div>
        }
      }
    }
  `,
})
export class Videos implements OnInit {
  protected readonly auth = inject(AuthService);
  private readonly api = inject(ApiService);
  private readonly sse = inject(StatusStreamService);

  protected readonly page = signal<Page<Video> | null>(null);
  protected readonly loading = signal(false);
  protected readonly error = signal<string | null>(null);
  protected readonly fmtBytes = formatBytes;
  protected readonly fmtDuration = formatDuration;

  private stops: (() => void)[] = [];

  constructor() {
    inject(DestroyRef).onDestroy(() => this.closeStreams());
  }

  ngOnInit(): void {
    void this.load(0);
  }

  protected async load(pageNo: number): Promise<void> {
    this.loading.set(true);
    this.error.set(null);
    try {
      const p = await this.api.listVideos(pageNo, 24);
      this.page.set(p);
      this.openStreams(p.items);
    } catch (e) {
      this.error.set(apiError(e).message);
    } finally {
      this.loading.set(false);
    }
  }

  /** Live status for everything that is still moving: UPLOADED -> PROCESSING n% -> READY. */
  private openStreams(items: Video[]): void {
    this.closeStreams();
    items.filter((v) => !isTerminal(v.status)).slice(0, MAX_STREAMS).forEach((v) => {
      this.stops.push(this.sse.watch(v.id, (ev) => this.apply(ev)));
    });
  }

  private closeStreams(): void {
    this.stops.forEach((s) => s());
    this.stops = [];
  }

  private apply(ev: StatusEvent): void {
    const p = this.page();
    if (!p) return;
    const before = p.items.find((v) => v.id === ev.videoId);
    if (!before) return;
    this.page.set({
      ...p,
      items: p.items.map((v) => v.id === ev.videoId
        ? { ...v, status: ev.status, progress: ev.progress, error: ev.error ?? undefined } : v),
    });
    if (ev.status === 'READY' && before.status !== 'READY') void this.refreshOne(ev.videoId); // thumbnail, duration
  }

  private async refreshOne(id: string): Promise<void> {
    try {
      const fresh = await this.api.getVideo(id);
      const p = this.page();
      if (p) this.page.set({ ...p, items: p.items.map((v) => (v.id === id ? fresh : v)) });
    } catch { /* the stream already updated the status */ }
  }

  protected async remove(v: Video): Promise<void> {
    if (!confirm(`Delete "${v.title}"? The video and all its renditions will be removed.`)) return;
    try {
      await this.api.deleteVideo(v.id);
      const p = this.page();
      if (p) this.page.set({ ...p, items: p.items.filter((x) => x.id !== v.id), totalItems: p.totalItems - 1 });
    } catch (e) {
      this.error.set(apiError(e).message);
    }
  }

  protected label(v: Video): string {
    return v.status === 'PROCESSING' ? `PROCESSING ${v.progress}%` : v.status;
  }

  protected placeholder(v: Video): string {
    switch (v.status) {
      case 'PROCESSING': return 'Transcoding…';
      case 'UPLOADED': return 'Queued';
      case 'FAILED': return 'Failed';
      case 'INITIATED': case 'UPLOADING': return 'Uploading…';
      default: return 'No preview';
    }
  }

  protected firstLine(s: string): string {
    return s.split('\n')[0];
  }
}
