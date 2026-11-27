import { Component, computed, inject, signal } from '@angular/core';
import { FormsModule } from '@angular/forms';
import { RouterLink } from '@angular/router';
import { formatBytes, formatDuration, formatSpeed } from '../../core/format';
import { UploadService } from '../../core/upload.service';

@Component({
  selector: 'app-upload',
  imports: [FormsModule, RouterLink],
  template: `
    <h1>Upload a video</h1>

    @for (s of up.resumable(); track s.videoId) {
      <div class="alert alert-info" data-testid="resume-banner">
        <strong>Unfinished upload found:</strong>
        <span class="mono">{{ s.filename }}</span> ({{ fmtBytes(s.sizeBytes) }}).
        Re-select <em>the same file</em> below to continue where it stopped - only the missing parts are sent.
        <button class="btn btn-sm btn-danger" style="margin-left:.5rem" (click)="up.discard(s)"
                data-testid="discard-session">Discard</button>
      </div>
    }

    @if (!up.busy() && up.phase() !== 'finished') {
      <div class="card">
        <div class="dropzone" [class.has-file]="file()">
          <input type="file" accept="video/*,.mkv,.mov,.avi" (change)="onFile($event)" data-testid="file-input">
          @if (file(); as f) {
            <p style="margin:.6rem 0 0">
              <strong>{{ f.name }}</strong> · {{ fmtBytes(f.size) }}
              @if (matching()) { <span class="chip chip-UPLOADING">will resume</span> }
            </p>
          }
        </div>
        <label for="title">Title</label>
        <input id="title" type="text" [(ngModel)]="title" placeholder="My video" maxlength="255" data-testid="title">
        @if (up.error()) { <div class="alert alert-error" role="alert" data-testid="upload-error">{{ up.error() }}</div> }
        <div class="btn-row" style="margin-top:1rem">
          <button class="btn btn-primary" (click)="start()" [disabled]="!file()" data-testid="start">
            {{ matching() ? 'Resume upload' : 'Start upload' }}
          </button>
        </div>
      </div>
    } @else {
      <div class="card" data-testid="upload-panel" [attr.data-phase]="up.phase()">
        <div class="btn-row" style="justify-content:space-between">
          <div>
            <strong data-testid="upload-file">{{ up.fileName() }}</strong>
            <span class="chip" [class]="'chip chip-' + phaseChip()" data-testid="upload-phase">{{ phaseLabel() }}</span>
          </div>
          @if (up.phase() !== 'finished') {
            <div class="btn-row">
              @if (up.phase() === 'uploading') {
                <button class="btn" (click)="up.pause('user')" data-testid="pause">⏸ Pause</button>
              }
              @if (up.phase() === 'paused') {
                <button class="btn btn-primary" (click)="up.resume()" data-testid="resume">▶ Resume</button>
              }
              @if (up.phase() === 'failed') {
                <button class="btn btn-primary" (click)="up.resume()" data-testid="retry">↻ Retry</button>
              }
              <button class="btn btn-danger" (click)="cancel()" data-testid="cancel">Cancel</button>
            </div>
          }
        </div>

        <div class="progress big" style="margin-top:.9rem" [class.processing]="up.phase() === 'paused'">
          <span [style.width.%]="up.percent()" data-testid="upload-bar"></span>
        </div>
        <div class="stats">
          <div><span class="k">Uploaded</span>
            <span class="v" data-testid="upload-bytes">{{ fmtBytes(up.bytesUploaded()) }} / {{ fmtBytes(up.totalBytes()) }}
              ({{ up.percent().toFixed(1) }}%)</span></div>
          <div><span class="k">Parts</span>
            <span class="v" data-testid="upload-parts">{{ up.partsDone() }} / {{ up.partCount() }}</span></div>
          <div><span class="k">Speed</span><span class="v" data-testid="upload-speed">{{ fmtSpeed(up.speedBps()) }}</span></div>
          <div><span class="k">ETA</span>
            <span class="v" data-testid="upload-eta">{{ up.etaSeconds() == null ? '–' : fmtDuration(up.etaSeconds()) }}</span></div>
          <div><span class="k">In flight</span><span class="v">{{ up.activeParts().length }}</span></div>
        </div>

        @if (up.notice()) { <div class="alert alert-info" data-testid="upload-notice">{{ up.notice() }}</div> }
        @if (up.error()) { <div class="alert alert-error" role="alert" data-testid="upload-error">{{ up.error() }}</div> }

        @if (up.phase() === 'finished' || up.videoStatus()) {
          <div style="margin-top:1rem" data-testid="processing-panel">
            <h2>Processing</h2>
            @if (up.videoStatus(); as st) {
              <div class="steps" data-testid="steps">
                <span class="chip chip-UPLOADED">UPLOADED ✓</span> →
                <span class="chip" [class]="'chip chip-' + (st.status === 'UPLOADED' ? 'UPLOADED' : st.status)"
                      data-testid="video-status">
                  {{ st.status === 'PROCESSING' ? 'PROCESSING ' + st.progress + '%' : st.status }}
                </span>
              </div>
              @if (st.status === 'PROCESSING' || st.status === 'UPLOADED') {
                <div class="progress processing big" style="margin-top:.7rem" [class.indeterminate]="st.progress === 0">
                  <span [style.width.%]="st.progress"></span>
                </div>
              }
              @if (st.status === 'READY') {
                <div class="alert alert-ok" data-testid="ready">Your video is ready.
                  <a [routerLink]="['/watch', st.videoId]" data-testid="watch-link">Watch it now →</a></div>
              }
              @if (st.status === 'FAILED') {
                <div class="alert alert-error" data-testid="failed">Processing failed: {{ st.error || 'unknown error' }}</div>
              }
            }
          </div>
        }
        @if (up.phase() === 'finished') {
          <div class="btn-row" style="margin-top:1rem">
            <button class="btn" (click)="another()" data-testid="upload-another">Upload another</button>
            <a class="btn" routerLink="/videos">Back to videos</a>
          </div>
        }
      </div>
    }
  `,
})
export class Upload {
  protected readonly up = inject(UploadService);
  protected readonly file = signal<File | null>(null);
  protected readonly title = signal('');
  protected readonly matching = computed(() => {
    const f = this.file();
    return !!f && !!this.up.findSession(f);
  });

  protected readonly fmtBytes = formatBytes;
  protected readonly fmtSpeed = formatSpeed;
  protected readonly fmtDuration = formatDuration;

  protected onFile(ev: Event): void {
    const f = (ev.target as HTMLInputElement).files?.[0] ?? null;
    this.file.set(f);
    if (f && !this.title()) this.title.set(f.name.replace(/\.[^.]+$/, ''));
  }

  protected start(): void {
    const f = this.file();
    if (!f) return;
    void this.up.begin(f, this.title());
  }

  protected async cancel(): Promise<void> {
    if (confirm('Cancel this upload? What was already sent will be discarded.')) {
      await this.up.cancel();
      this.file.set(null);
    }
  }

  protected another(): void {
    this.up.reset();
    this.file.set(null);
    this.title.set('');
  }

  protected phaseLabel(): string {
    const p = this.up.phase();
    if (p === 'paused') return this.up.pauseReason() === 'offline' ? 'paused (offline)' : 'paused';
    return p;
  }

  protected phaseChip(): string {
    switch (this.up.phase()) {
      case 'uploading': return 'UPLOADING';
      case 'paused': return 'PROCESSING';
      case 'failed': return 'FAILED';
      case 'finished': return 'READY';
      default: return 'INITIATED';
    }
  }
}
