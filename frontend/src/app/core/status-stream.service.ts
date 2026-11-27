import { Injectable, inject } from '@angular/core';
import { AuthService } from './auth.service';
import { StatusEvent, isTerminal } from './models';

/**
 * Server-Sent Events over fetch() + ReadableStream.
 *
 * The browser's EventSource cannot send an Authorization header, and putting the JWT in the URL would
 * leak it into logs, so the stream is read manually. Reconnects with backoff if the connection drops
 * before the video reaches a terminal status.
 */
@Injectable({ providedIn: 'root' })
export class StatusStreamService {
  private readonly auth = inject(AuthService);

  /** @returns a function that stops watching */
  watch(videoId: string, onEvent: (e: StatusEvent) => void): () => void {
    let stopped = false;
    let controller: AbortController | null = null;

    const run = async () => {
      let attempt = 0;
      while (!stopped) {
        controller = new AbortController();
        try {
          const token = this.auth.token();
          const res = await fetch(`/api/videos/${videoId}/events`, {
            headers: { Accept: 'text/event-stream', ...(token ? { Authorization: `Bearer ${token}` } : {}) },
            signal: controller.signal,
            cache: 'no-store',
          });
          if (res.status === 401 || res.status === 404) return; // logged out / video gone: nothing to follow
          if (!res.ok || !res.body) throw new Error(`SSE HTTP ${res.status}`);
          attempt = 0;
          let terminal = false;
          await readEvents(res.body, (name, data) => {
            if (name !== 'status') return;
            const ev = JSON.parse(data) as StatusEvent;
            onEvent(ev);
            if (isTerminal(ev.status)) terminal = true;
          });
          if (terminal) return;
        } catch {
          if (stopped) return;
        }
        await new Promise((r) => setTimeout(r, Math.min(1000 * 2 ** attempt++, 10_000)));
      }
    };
    void run();
    return () => {
      stopped = true;
      controller?.abort();
    };
  }
}

/** Minimal SSE frame parser: `event:` / `data:` lines, blank line terminates a frame, `:` lines are comments. */
export async function readEvents(
  body: ReadableStream<Uint8Array>,
  onFrame: (event: string, data: string) => void,
): Promise<void> {
  const reader = body.getReader();
  const decoder = new TextDecoder();
  let buffer = '';
  try {
    for (;;) {
      const { value, done } = await reader.read();
      if (done) return;
      buffer += decoder.decode(value, { stream: true });
      let idx: number;
      while ((idx = buffer.search(/\r?\n\r?\n/)) >= 0) {
        const frame = buffer.slice(0, idx);
        buffer = buffer.slice(idx).replace(/^\r?\n\r?\n/, '');
        let event = 'message';
        const data: string[] = [];
        for (const line of frame.split(/\r?\n/)) {
          if (line.startsWith(':')) continue;
          if (line.startsWith('event:')) event = line.slice(6).trim();
          else if (line.startsWith('data:')) data.push(line.slice(5).replace(/^ /, ''));
        }
        if (data.length) onFrame(event, data.join('\n'));
      }
    }
  } finally {
    reader.releaseLock();
  }
}
