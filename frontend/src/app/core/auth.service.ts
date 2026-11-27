import { HttpClient } from '@angular/common/http';
import { Injectable, computed, inject, signal } from '@angular/core';
import { Router } from '@angular/router';
import { firstValueFrom } from 'rxjs';
import { LoginResponse } from './models';

interface StoredAuth { token: string; username: string; roles: string[]; expiresAt: number; }

const KEY = 'video-demo.auth';

@Injectable({ providedIn: 'root' })
export class AuthService {
  private readonly http = inject(HttpClient);
  private readonly router = inject(Router);
  private readonly state = signal<StoredAuth | null>(this.load());

  readonly username = computed(() => this.state()?.username ?? null);
  readonly roles = computed(() => this.state()?.roles ?? []);
  readonly isAdmin = computed(() => this.roles().includes('ADMIN'));
  readonly isAuthenticated = computed(() => {
    const s = this.state();
    return !!s && s.expiresAt > Date.now();
  });

  token(): string | null {
    const s = this.state();
    return s && s.expiresAt > Date.now() ? s.token : null;
  }

  async login(username: string, password: string): Promise<void> {
    const res = await firstValueFrom(this.http.post<LoginResponse>('/api/auth/login', { username, password }));
    const stored: StoredAuth = {
      token: res.accessToken,
      username: res.username,
      roles: res.roles,
      expiresAt: Date.now() + res.expiresIn * 1000,
    };
    this.state.set(stored);
    try { localStorage.setItem(KEY, JSON.stringify(stored)); } catch { /* storage unavailable */ }
  }

  logout(redirect = true): void {
    this.state.set(null);
    try { localStorage.removeItem(KEY); } catch { /* ignore */ }
    if (redirect) void this.router.navigate(['/login']);
  }

  private load(): StoredAuth | null {
    try {
      const raw = localStorage.getItem(KEY);
      if (!raw) return null;
      const s = JSON.parse(raw) as StoredAuth;
      return s.expiresAt > Date.now() ? s : null;
    } catch {
      return null;
    }
  }
}
