package com.example.transcoder.service;

import com.example.transcoder.queue.ClaimedJob;
import java.util.concurrent.atomic.AtomicInteger;

/** Mutable state of one running job, shared between the job thread and the heartbeat thread. */
public final class RunContext {

    private final ClaimedJob job;
    private final AtomicInteger progress = new AtomicInteger();
    private volatile boolean leaseLost;
    private volatile boolean shutdown;

    public RunContext(ClaimedJob job) {
        this.job = job;
    }

    public ClaimedJob job() { return job; }
    public int progress() { return progress.get(); }

    /** Progress only ever moves forward (ffmpeg and upload phases report independently). */
    public void progress(int value) {
        progress.accumulateAndGet(value, Math::max);
    }

    public boolean leaseLost() { return leaseLost; }
    public void markLeaseLost() { this.leaseLost = true; }
    public boolean shuttingDown() { return shutdown; }
    public void markShutdown() { this.shutdown = true; }

    /** True when the job must stop right now. */
    public boolean cancelled() {
        return leaseLost || shutdown;
    }
}
