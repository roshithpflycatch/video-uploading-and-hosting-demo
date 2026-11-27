import { Component, inject } from '@angular/core';
import { RouterLink, RouterLinkActive, RouterOutlet } from '@angular/router';
import { AuthService } from './core/auth.service';
import { UploadService } from './core/upload.service';
import { formatBytes } from './core/format';
import { NetworkInfoComponent } from './features/network/network-info';

@Component({
  selector: 'app-root',
  imports: [RouterOutlet, RouterLink, RouterLinkActive, NetworkInfoComponent],
  template: `
    @if (auth.isAuthenticated()) {
      <header class="topbar">
        <a class="brand" routerLink="/videos">▶ Video Platform</a>
        <nav>
          <a routerLink="/videos" routerLinkActive="active" data-testid="nav-videos">Videos</a>
          <a routerLink="/upload" routerLinkActive="active" data-testid="nav-upload">Upload</a>
        </nav>
        <div class="spacer"></div>
        @if (upload.busy()) {
          <a class="upload-pill" routerLink="/upload" data-testid="upload-pill">
            ⬆ {{ upload.percent().toFixed(0) }}%
            @if (upload.phase() === 'paused') { · paused }
            · {{ formatBytes(upload.bytesUploaded()) }}
          </a>
        }
        <span class="user" data-testid="whoami">
          {{ auth.username() }}
          @if (auth.isAdmin()) { <span class="chip chip-admin">admin</span> }
        </span>
        <button class="btn btn-ghost" (click)="auth.logout()" data-testid="logout">Sign out</button>
      </header>
    }
    <main class="page"><router-outlet /></main>
    <app-network-info />
  `,
})
export class App {
  protected readonly auth = inject(AuthService);
  protected readonly upload = inject(UploadService);
  protected readonly formatBytes = formatBytes;
}
