import { Component, inject, signal } from '@angular/core';
import { ApiService } from '../../core/api.service';
import { NetworkInfo } from '../../core/models';

/**
 * Footer on every page (login included): the addresses other devices on the same Wi-Fi can use to open the app.
 * The API cannot see the host's LAN IPs from inside Docker; they come from the host-info sidecar or HOST_IPS.
 */
@Component({
  selector: 'app-network-info',
  styles: [':host { display: contents; }'], // let the sticky bar relate to <body>, not to this host element
  template: `
    @if (info(); as i) {
      <footer class="netinfo" data-testid="network-info">
        <div class="netinfo-row">
          <strong>🌐 Open on other devices (same Wi-Fi)</strong>
          @for (url of i.networkUrls; track url) {
            <span class="netinfo-item">
              <a [href]="url" target="_blank" rel="noopener" class="mono" data-testid="network-url">{{ url }}</a>
              @if (url === i.currentUrl) { <span class="muted small">(this tab)</span> }
              <button type="button" class="btn btn-ghost btn-sm" (click)="copy(url)" data-testid="network-copy">
                {{ copied() === url ? 'Copied ✓' : 'Copy' }}
              </button>
            </span>
          } @empty {
            <span class="muted" data-testid="network-unknown">
              Address not detected. Use <span class="mono">http://&lt;this computer's IP&gt;{{ port }}</span>
              or set <span class="mono">HOST_IPS</span> in <span class="mono">.env</span>.
            </span>
          }
        </div>
        <div class="muted small">
          You are connected via <span class="mono">{{ i.currentUrl }}</span>.
          Phones and laptops must be on the same network, and this computer's firewall must allow the port.
        </div>
      </footer>
    }
  `,
})
export class NetworkInfoComponent {
  private readonly api = inject(ApiService);
  protected readonly info = signal<NetworkInfo | null>(null);
  protected readonly copied = signal<string | null>(null);
  protected readonly port = location.port ? `:${location.port}` : '';

  constructor() {
    this.api.networkInfo().then((i) => this.info.set(i)).catch(() => this.info.set(null));
  }

  protected async copy(url: string): Promise<void> {
    if (!(await this.tryClipboardApi(url))) this.legacyCopy(url);
    this.copied.set(url);
    setTimeout(() => this.copied.set(null), 1800);
  }

  /** navigator.clipboard only exists in secure contexts (https / localhost) - not on http://192.168.x.x. */
  private async tryClipboardApi(text: string): Promise<boolean> {
    try {
      await navigator.clipboard.writeText(text);
      return true;
    } catch {
      return false;
    }
  }

  private legacyCopy(text: string): void {
    const ta = document.createElement('textarea');
    ta.value = text;
    ta.style.position = 'fixed';
    ta.style.opacity = '0';
    document.body.appendChild(ta);
    ta.select();
    try { document.execCommand('copy'); } finally { ta.remove(); }
  }
}
