import { Component, inject, input, signal } from '@angular/core';
import { FormsModule } from '@angular/forms';
import { Router } from '@angular/router';
import { apiError } from '../../core/api.service';
import { AuthService } from '../../core/auth.service';

@Component({
  selector: 'app-login',
  imports: [FormsModule],
  template: `
    <div class="card login-card">
      <h1>Sign in</h1>
      <form (ngSubmit)="submit()">
        <label for="username">Username</label>
        <input id="username" name="username" type="text" autocomplete="username"
               [(ngModel)]="username" data-testid="username" required>
        <label for="password">Password</label>
        <input id="password" name="password" type="password" autocomplete="current-password"
               [(ngModel)]="password" data-testid="password" required>
        @if (error()) {
          <div class="alert alert-error" role="alert" data-testid="login-error">{{ error() }}</div>
        }
        <div class="btn-row" style="margin-top:1rem">
          <button class="btn btn-primary" type="submit" [disabled]="busy()" data-testid="login-submit">
            {{ busy() ? 'Signing in…' : 'Sign in' }}
          </button>
        </div>
      </form>
      <p class="muted small" style="margin-top:1.25rem">
        Demo users: <span class="mono">admin / admin</span> (sees every video) and
        <span class="mono">user / user</span> (sees only their own).
      </p>
    </div>
  `,
})
export class Login {
  private readonly auth = inject(AuthService);
  private readonly router = inject(Router);
  /** bound from ?returnUrl= by withComponentInputBinding() */
  readonly returnUrl = input<string>();

  protected readonly username = signal('');
  protected readonly password = signal('');
  protected readonly busy = signal(false);
  protected readonly error = signal<string | null>(null);

  constructor() {
    if (this.auth.isAuthenticated()) void this.router.navigateByUrl('/videos');
  }

  protected async submit(): Promise<void> {
    this.busy.set(true);
    this.error.set(null);
    try {
      await this.auth.login(this.username().trim(), this.password());
      const target = this.returnUrl();
      await this.router.navigateByUrl(target && target.startsWith('/') ? target : '/videos');
    } catch (e) {
      const err = apiError(e);
      this.error.set(err.code === 'BAD_CREDENTIALS' ? 'Invalid username or password.' : err.message);
    } finally {
      this.busy.set(false);
    }
  }
}
