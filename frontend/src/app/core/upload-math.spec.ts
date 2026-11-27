import {
  MAX_ATTEMPTS, PARALLELISM, RateEstimator, backoffMs, fingerprintOf, missingParts, partCountFor, partLength,
  partRange,
} from './upload-math';

const MiB = 1024 * 1024;

describe('chunk planning', () => {
  it('splits a file into 10 MiB parts with a short last part', () => {
    const size = 25 * MiB;
    expect(partCountFor(size, 10 * MiB)).toBe(3);
    expect(partRange(1, 10 * MiB, size)).toEqual({ start: 0, end: 10 * MiB });
    expect(partRange(2, 10 * MiB, size)).toEqual({ start: 10 * MiB, end: 20 * MiB });
    expect(partRange(3, 10 * MiB, size)).toEqual({ start: 20 * MiB, end: 25 * MiB });
    expect(partLength(3, 10 * MiB, size)).toBe(5 * MiB);
  });

  it('handles exact multiples and tiny files', () => {
    expect(partCountFor(20 * MiB, 10 * MiB)).toBe(2);
    expect(partCountFor(1, 10 * MiB)).toBe(1);
    expect(partLength(1, 10 * MiB, 1)).toBe(1);
  });

  it('the parts tile the file exactly (no gaps, no overlap)', () => {
    const size = 1_234_567_891;
    const count = partCountFor(size, 10 * MiB);
    let expectedStart = 0;
    for (let n = 1; n <= count; n++) {
      const { start, end } = partRange(n, 10 * MiB, size);
      expect(start).toBe(expectedStart);
      expectedStart = end;
    }
    expect(expectedStart).toBe(size);
  });

  it('lists missing parts in ascending order', () => {
    expect(missingParts(5, new Set([2, 4]))).toEqual([1, 3, 5]);
    expect(missingParts(3, new Set([1, 2, 3]))).toEqual([]);
  });
});

describe('retry schedule', () => {
  it('backs off 1s, 2s, 4s, 8s and allows 5 tries', () => {
    expect([1, 2, 3, 4].map(backoffMs)).toEqual([1000, 2000, 4000, 8000]);
    expect(MAX_ATTEMPTS).toBe(5);
  });

  it('never waits for a non-failure and caps the exponent', () => {
    expect(backoffMs(0)).toBe(0);
    expect(backoffMs(9)).toBe(8000);
  });

  it('uploads 4 parts in parallel', () => {
    expect(PARALLELISM).toBe(4);
  });
});

describe('fingerprint', () => {
  it('is name + size + lastModified and changes when any of them changes', () => {
    const f = { name: 'a.mp4', size: 10, lastModified: 1700000000000 };
    expect(fingerprintOf(f)).toBe('a.mp4|10|1700000000000');
    expect(fingerprintOf({ ...f })).toBe(fingerprintOf(f));
    expect(fingerprintOf({ ...f, name: 'b.mp4' })).not.toBe(fingerprintOf(f));
    expect(fingerprintOf({ ...f, size: 11 })).not.toBe(fingerprintOf(f));
    expect(fingerprintOf({ ...f, lastModified: 1 })).not.toBe(fingerprintOf(f));
  });
});

describe('RateEstimator (speed / ETA smoothing)', () => {
  it('reports nothing until it has two samples', () => {
    const r = new RateEstimator();
    r.sample(0, 1000);
    expect(r.speed).toBe(0);
    expect(r.etaSeconds(1000)).toBeNull();
  });

  it('converges on a steady rate and derives the ETA from it', () => {
    const r = new RateEstimator();
    let t = 1000;
    for (let i = 0; i <= 20; i++, t += 500) r.sample(i * 1_000_000, t); // 2 MB/s
    expect(r.speed).toBeCloseTo(2_000_000, -3);
    expect(r.etaSeconds(10_000_000)).toBeCloseTo(5, 1);
  });

  it('smooths a burst instead of jumping to it', () => {
    const r = new RateEstimator(0.25);
    let t = 1000;
    let bytes = 0;
    for (let i = 0; i < 10; i++, t += 500) { r.sample(bytes, t); bytes += 1_000_000; } // steady 2 MB/s
    const before = r.speed;
    r.sample(bytes + 20_000_000, t); // one huge burst (40 MB/s instantaneous)
    expect(r.speed).toBeGreaterThan(before);
    expect(r.speed).toBeLessThan(15_000_000); // far below the instantaneous 40 MB/s
  });

  it('re-baselines when progress goes backwards (aborted in-flight part) instead of going negative', () => {
    const r = new RateEstimator();
    r.sample(0, 1000);
    r.sample(5_000_000, 1500);
    const before = r.speed;
    r.sample(1_000_000, 2000); // an abort dropped the in-flight bytes
    expect(r.speed).toBe(before);
    r.sample(2_000_000, 2500);
    expect(r.speed).toBeGreaterThan(0);
  });
});
