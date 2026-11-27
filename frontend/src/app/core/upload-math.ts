/**
 * Pure helpers for the chunked uploader. Kept free of Angular/DOM so they are trivially testable.
 */

/** Parallel part uploads. */
export const PARALLELISM = 4;
/** Total tries per part (1 initial + 4 retries). */
export const MAX_ATTEMPTS = 5;

/**
 * Delay before the next try after the Nth failed attempt (1-based): 1s, 2s, 4s, 8s.
 * After the 5th failure there is no further try, so no delay is defined for it.
 */
export function backoffMs(failedAttempts: number): number {
  if (failedAttempts < 1) return 0;
  return 1000 * 2 ** (Math.min(failedAttempts, MAX_ATTEMPTS - 1) - 1);
}

export function partCountFor(sizeBytes: number, partSize: number): number {
  return Math.max(1, Math.ceil(sizeBytes / partSize));
}

/** Byte range [start, end) of a 1-based part number. */
export function partRange(partNumber: number, partSize: number, sizeBytes: number): { start: number; end: number } {
  const start = (partNumber - 1) * partSize;
  return { start, end: Math.min(start + partSize, sizeBytes) };
}

export function partLength(partNumber: number, partSize: number, sizeBytes: number): number {
  const { start, end } = partRange(partNumber, partSize, sizeBytes);
  return Math.max(0, end - start);
}

/** name + size + lastModified: stable across page refreshes for the same file on disk. */
export function fingerprintOf(file: { name: string; size: number; lastModified: number }): string {
  return `${file.name}|${file.size}|${file.lastModified}`;
}

/** Part numbers 1..count that are not in `done`, ascending. */
export function missingParts(count: number, done: ReadonlySet<number>): number[] {
  const missing: number[] = [];
  for (let n = 1; n <= count; n++) if (!done.has(n)) missing.push(n);
  return missing;
}

/**
 * Smoothed throughput / ETA. Feed it the cumulative uploaded byte count every ~250-500 ms.
 * An exponential moving average keeps the displayed speed and ETA from jumping around.
 */
export class RateEstimator {
  private lastBytes = 0;
  private lastTime = 0;
  private ema = 0;

  constructor(private readonly alpha = 0.25) {}

  reset(bytes = 0, nowMs = 0): void {
    this.lastBytes = bytes;
    this.lastTime = nowMs;
    this.ema = 0;
  }

  sample(bytes: number, nowMs: number): void {
    if (this.lastTime === 0) {
      this.lastBytes = bytes;
      this.lastTime = nowMs;
      return;
    }
    const dt = (nowMs - this.lastTime) / 1000;
    if (dt <= 0) return;
    if (bytes < this.lastBytes) {
      // progress went backwards (an in-flight part was aborted): re-baseline, don't report negative speed
      this.lastBytes = bytes;
      this.lastTime = nowMs;
      return;
    }
    const instant = (bytes - this.lastBytes) / dt;
    this.ema = this.ema === 0 ? instant : this.alpha * instant + (1 - this.alpha) * this.ema;
    this.lastBytes = bytes;
    this.lastTime = nowMs;
  }

  /** bytes per second (0 until two samples have been seen) */
  get speed(): number {
    return this.ema;
  }

  etaSeconds(remainingBytes: number): number | null {
    if (this.ema <= 0 || remainingBytes < 0) return null;
    return remainingBytes / this.ema;
  }
}
