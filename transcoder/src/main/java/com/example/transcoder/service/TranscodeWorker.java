package com.example.transcoder.service;

import com.example.transcoder.config.TranscoderProperties;
import com.example.transcoder.ffmpeg.FfmpegRunner;
import com.example.transcoder.ffmpeg.PermanentFailureException;
import com.example.transcoder.queue.ClaimedJob;
import com.example.transcoder.queue.JobQueue;
import jakarta.annotation.PreDestroy;
import java.util.List;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

/**
 * Polls the queue every 2 s, keeps at most {@code concurrency} FFmpeg jobs running, and heartbeats the
 * lease of each running job so a crashed worker's jobs can be re-claimed by another replica.
 */
@Component
public class TranscodeWorker {

    private static final Logger log = LoggerFactory.getLogger(TranscodeWorker.class);

    private final JobQueue queue;
    private final TranscodeService service;
    private final int concurrency;
    private final ExecutorService executor;
    private final ConcurrentHashMap<Long, RunContext> running = new ConcurrentHashMap<>();
    private final AtomicInteger busy = new AtomicInteger();
    private volatile boolean stopping;

    public TranscodeWorker(JobQueue queue, TranscodeService service, TranscoderProperties props) {
        this.queue = queue;
        this.service = service;
        this.concurrency = props.effectiveConcurrency();
        this.executor = Executors.newFixedThreadPool(concurrency, r -> {
            Thread t = new Thread(r, "transcode-" + System.nanoTime() % 10_000);
            t.setDaemon(false);
            return t;
        });
        log.info("Transcoder worker '{}' ready: concurrency={}, lease={}, maxAttempts={}",
                props.workerId(), concurrency, props.lease(), props.maxAttempts());
    }

    @Scheduled(fixedDelayString = "${transcoder.poll-interval}")
    public void poll() {
        if (stopping) return;
        int free = concurrency - busy.get();
        if (free <= 0) return;
        List<ClaimedJob> jobs;
        try {
            jobs = queue.claim(free);
        } catch (RuntimeException e) {
            log.warn("Could not poll the queue: {}", e.toString());
            return;
        }
        for (ClaimedJob job : jobs) {
            busy.incrementAndGet();
            RunContext ctx = new RunContext(job);
            running.put(job.jobId(), ctx);
            executor.submit(() -> run(ctx));
        }
    }

    /** Extends the lease of every running job; a false answer means someone else owns it now. */
    @Scheduled(fixedDelayString = "${transcoder.heartbeat-interval}")
    public void heartbeat() {
        for (RunContext ctx : running.values()) {
            try {
                if (!queue.heartbeat(ctx.job(), ctx.progress())) {
                    log.warn("Lost the lease on job {} (re-claimed elsewhere or video deleted): stopping it",
                            ctx.job().jobId());
                    ctx.markLeaseLost();
                }
            } catch (RuntimeException e) {
                log.warn("Heartbeat for job {} failed (will retry): {}", ctx.job().jobId(), e.toString());
            }
        }
    }

    void run(RunContext ctx) {
        ClaimedJob job = ctx.job();
        try {
            service.process(job, ctx);
        } catch (JobQueue.LeaseLostException e) {
            log.warn("Job {}: {}", job.jobId(), e.getMessage());
        } catch (Throwable t) {
            handleFailure(ctx, t);
        } finally {
            running.remove(job.jobId());
            busy.decrementAndGet();
        }
    }

    private void handleFailure(RunContext ctx, Throwable t) {
        ClaimedJob job = ctx.job();
        try {
            if (ctx.leaseLost()) {
                log.warn("Job {} stopped because its lease was lost; leaving it to the new owner", job.jobId());
            } else if (ctx.shuttingDown()) {
                queue.release(job);
            } else if (t instanceof PermanentFailureException) {
                queue.fail(job, t.getMessage(), true);
            } else if (t instanceof FfmpegRunner.CancelledException) {
                queue.release(job);
            } else {
                log.error("Job {} attempt {} failed", job.jobId(), job.attempt(), t);
                queue.fail(job, describe(t), false);
            }
        } catch (RuntimeException e) {
            log.error("Could not record the outcome of job {}; its lease will expire and it will be retried",
                    job.jobId(), e);
        }
    }

    private static String describe(Throwable t) {
        String m = t.getMessage() == null ? "" : t.getMessage();
        return t.getClass().getSimpleName() + (m.isEmpty() ? "" : ": " + m);
    }

    /** Graceful stop (docker stop / compose restart): kill ffmpeg, hand the jobs back immediately. */
    @PreDestroy
    void shutdown() {
        stopping = true;
        running.values().forEach(RunContext::markShutdown);
        executor.shutdown();
        try {
            if (!executor.awaitTermination(30, TimeUnit.SECONDS)) {
                executor.shutdownNow();
            }
        } catch (InterruptedException e) {
            executor.shutdownNow();
            Thread.currentThread().interrupt();
        }
    }
}
