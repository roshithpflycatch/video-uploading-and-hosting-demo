import { Component, DestroyRef, ElementRef, OnInit, inject, input, signal, viewChild } from '@angular/core';
import { RouterLink } from '@angular/router';
import type Hls from 'hls.js';
import type { Level } from 'hls.js';
import { ApiService, apiError } from '../../core/api.service';
import { formatBitrate, formatDuration } from '../../core/format';
import { PlaybackResponse, Video } from '../../core/models';

interface QualityOption { index: number; label: string; }

@Component({
  selector: 'app-watch',
  imports: [RouterLink],
  template: `
    <div class="btn-row" style="margin-bottom:1rem"><a routerLink="/videos">← Back to videos</a></div>

    @if (error()) { <div class="alert alert-error" role="alert" data-testid="player-error">{{ error() }}</div> }

    @if (video(); as v) {
      <h1 data-testid="title">{{ v.title }}</h1>
    }

    <div class="player-wrap">
      <video #player controls playsinline data-testid="video"></video>
    </div>

    <div class="card" style="margin-top:1rem">
      <div class="player-bar">
        @if (native()) {
          <span class="muted">Native HLS playback (Safari) - the browser picks the quality automatically.</span>
        } @else {
          <label for="quality" style="margin:0">Quality</label>
          <select id="quality" data-testid="quality" [value]="selected()" (change)="choose($event)">
            <option value="-1">Auto</option>
            @for (q of qualities(); track q.index) {
              <option [value]="q.index">{{ q.label }}</option>
            }
          </select>
        }
        <span>Now playing: <strong data-testid="current-rendition">{{ current() }}</strong>
          @if (selected() === -1 && !native()) { <span class="muted small">(auto)</span> }
        </span>
        <span>Buffer: <strong data-testid="buffer">{{ buffer().toFixed(1) }} s</strong></span>
        @if (video()?.durationSec; as d) { <span class="muted">Length {{ fmtDuration(d) }}</span> }
      </div>
    </div>
  `,
})
export class Watch implements OnInit {
  /** :id route param (bound by withComponentInputBinding) */
  readonly id = input.required<string>();

  private readonly api = inject(ApiService);
  private readonly playerRef = viewChild.required<ElementRef<HTMLVideoElement>>('player');

  protected readonly video = signal<Video | null>(null);
  protected readonly error = signal<string | null>(null);
  protected readonly qualities = signal<QualityOption[]>([]);
  protected readonly selected = signal(-1);
  protected readonly current = signal('–');
  protected readonly buffer = signal(0);
  protected readonly native = signal(false);
  protected readonly fmtDuration = formatDuration;

  private hls: Hls | null = null;
  private bufferTimer: ReturnType<typeof setInterval> | null = null;
  private refreshing = false;
  private destroyed = false;

  constructor() {
    inject(DestroyRef).onDestroy(() => {
      this.destroyed = true;
      if (this.bufferTimer) clearInterval(this.bufferTimer);
      this.hls?.destroy();
    });
  }

  async ngOnInit(): Promise<void> {
    try {
      const [video, playback] = await Promise.all([this.api.getVideo(this.id()), this.api.playback(this.id())]);
      this.video.set(video);
      await this.attach(playback);
    } catch (e) {
      const err = apiError(e);
      this.error.set(err.code === 'VIDEO_NOT_READY' ? 'This video is not ready for playback yet.' : err.message);
    }
  }

  private async attach(playback: PlaybackResponse): Promise<void> {
    const el = this.playerRef().nativeElement;
    // hls.js is large: load it only on this page
    const { default: HlsLib } = await import('hls.js');
    if (this.destroyed) return;

    this.bufferTimer = setInterval(() => this.buffer.set(bufferedAhead(el)), 250);

    if (HlsLib.isSupported()) {
      const hls = new HlsLib({ capLevelToPlayerSize: false, startLevel: -1 });
      this.hls = hls;
      hls.on(HlsLib.Events.MANIFEST_PARSED, (_e, data) => {
        this.qualities.set(sortedLevels(data.levels));
      });
      hls.on(HlsLib.Events.LEVEL_SWITCHED, (_e, data) => this.current.set(levelName(hls.levels[data.level])));
      hls.on(HlsLib.Events.ERROR, (_e, data) => {
        // An expired/invalid signed URL answers 403 from nginx: ask the API for a fresh one.
        if (data.response?.code === 403) void this.renewPlayback();
        else if (data.fatal) this.error.set(`Playback error: ${data.details}`);
      });
      hls.loadSource(playback.url); // token is part of the path: relative playlist/segment URIs inherit it
      hls.attachMedia(el);
      void el.play().catch(() => { /* autoplay blocked: user presses play */ });
    } else if (el.canPlayType('application/vnd.apple.mpegurl')) {
      this.native.set(true);
      el.src = playback.url;
      this.current.set('automatic (native)');
      void el.play().catch(() => { /* autoplay blocked */ });
    } else {
      this.error.set('This browser cannot play HLS.');
    }
  }

  protected choose(ev: Event): void {
    const index = Number((ev.target as HTMLSelectElement).value);
    this.selected.set(index);
    if (this.hls) {
      this.hls.currentLevel = index; // -1 = Auto (ABR); otherwise switch immediately
      if (index >= 0) this.current.set(levelName(this.hls.levels[index]));
    }
  }

  /** The signed URL expired mid-playback: fetch a new one and carry on from the same position. */
  private async renewPlayback(): Promise<void> {
    if (this.refreshing || !this.hls) return;
    this.refreshing = true;
    try {
      const el = this.playerRef().nativeElement;
      const position = el.currentTime;
      const wasPaused = el.paused;
      const fresh = await this.api.playback(this.id());
      this.hls.loadSource(fresh.url);
      this.hls.startLoad(position);
      el.currentTime = position;
      if (!wasPaused) void el.play().catch(() => undefined);
    } catch (e) {
      this.error.set(apiError(e).message);
    } finally {
      this.refreshing = false;
    }
  }
}

function sortedLevels(levels: Level[]): QualityOption[] {
  return levels
    .map((l, index) => ({ index, label: levelName(l), height: l.height }))
    .sort((a, b) => a.height - b.height)
    .map(({ index, label }) => ({ index, label }));
}

function levelName(l: Level | undefined): string {
  if (!l) return '–';
  const name = l.height ? `${l.height}p` : (l.name ?? 'level');
  return `${name} (${l.width}×${l.height}, ${formatBitrate(l.bitrate)})`.replace(/^(\d+p) \(/, '$1 (');
}

/** Seconds of video buffered ahead of the playhead. */
function bufferedAhead(el: HTMLVideoElement): number {
  const t = el.currentTime;
  const b = el.buffered;
  for (let i = 0; i < b.length; i++) {
    if (t >= b.start(i) - 0.1 && t <= b.end(i)) return Math.max(0, b.end(i) - t);
  }
  return 0;
}
