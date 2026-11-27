package com.example.transcoder.queue;

import com.example.transcoder.config.TranscoderProperties;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Component;
import org.springframework.transaction.support.TransactionTemplate;

@Component
public class DbJobQueue implements JobQueue {

    private static final Logger log = LoggerFactory.getLogger(DbJobQueue.class);

    private final JdbcClient jdbc;
    private final TransactionTemplate tx;
    private final String workerId;
    private final int maxAttempts;
    private final Duration retryBackoff;
    private final double leaseSeconds;

    @Autowired
    public DbJobQueue(JdbcClient jdbc, TransactionTemplate tx, TranscoderProperties props) {
        this(jdbc, tx, props.workerId(), props.maxAttempts(), props.retryBackoff(), props.lease());
    }

    public DbJobQueue(JdbcClient jdbc, TransactionTemplate tx, String workerId, int maxAttempts,
                      Duration retryBackoff, Duration lease) {
        this.jdbc = jdbc;
        this.tx = tx;
        this.workerId = workerId;
        this.maxAttempts = maxAttempts;
        this.retryBackoff = retryBackoff;
        this.leaseSeconds = lease.toMillis() / 1000.0;
    }

    private record Candidate(long id, UUID videoId, int attempts) {}

    /**
     * The heart of multi-worker safety. {@code FOR UPDATE SKIP LOCKED} makes concurrent claimers
     * skip rows another transaction already holds instead of blocking on (or double-taking) them,
     * so N replicas drain the queue without ever processing the same job twice.
     *
     * <p>A RUNNING job whose heartbeat (locked_at) is older than the lease is treated as orphaned
     * (its worker was killed) and becomes claimable again - that is the crash-recovery path.
     */
    @Override
    public List<ClaimedJob> claim(int limit) {
        if (limit <= 0) {
            return List.of();
        }
        List<ClaimedJob> claimed = tx.execute(status -> {
            List<Candidate> candidates = jdbc.sql("""
                            SELECT id, video_id, attempts
                            FROM transcode_job
                            WHERE (status = 'QUEUED' AND run_after <= now())
                               OR (status = 'RUNNING' AND locked_at < now() - make_interval(secs => :lease))
                            ORDER BY created_at, id
                            LIMIT :limit
                            FOR UPDATE SKIP LOCKED
                            """)
                    .param("lease", leaseSeconds)
                    .param("limit", limit)
                    .query((rs, n) -> new Candidate(rs.getLong("id"), rs.getObject("video_id", UUID.class), rs.getInt("attempts")))
                    .list();

            List<ClaimedJob> mine = new ArrayList<>();
            for (Candidate c : candidates) {
                if (c.attempts() >= maxAttempts) {
                    // It was RUNNING on its last allowed attempt and the worker died: give up.
                    failForGood(c.id(), c.videoId(), "Worker stopped responding on attempt " + c.attempts()
                            + "; giving up after " + maxAttempts + " attempts");
                    continue;
                }
                int attempt = c.attempts() + 1;
                jdbc.sql("""
                                UPDATE transcode_job
                                SET status = 'RUNNING', attempts = :attempt, locked_at = now(), locked_by = :worker,
                                    progress = 0, updated_at = now()
                                WHERE id = :id
                                """)
                        .param("attempt", attempt).param("worker", workerId).param("id", c.id()).update();
                jdbc.sql("UPDATE video SET status = 'PROCESSING', updated_at = now() WHERE id = :v")
                        .param("v", c.videoId()).update();
                mine.add(new ClaimedJob(c.id(), c.videoId(), attempt));
            }
            return mine;
        });
        if (claimed != null && !claimed.isEmpty()) {
            log.info("Claimed {} job(s): {}", claimed.size(), claimed);
        }
        return claimed == null ? List.of() : claimed;
    }

    @Override
    public boolean heartbeat(ClaimedJob job, int progress) {
        int updated = jdbc.sql("""
                        UPDATE transcode_job SET locked_at = now(), progress = :progress, updated_at = now()
                        WHERE id = :id AND status = 'RUNNING' AND locked_by = :worker AND attempts = :attempt
                        """)
                .param("progress", Math.max(0, Math.min(99, progress)))
                .param("id", job.jobId()).param("worker", workerId).param("attempt", job.attempt())
                .update();
        return updated == 1;
    }

    @Override
    public void complete(ClaimedJob job, JobResult result) {
        tx.executeWithoutResult(status -> {
            int updated = jdbc.sql("""
                            UPDATE transcode_job
                            SET status = 'DONE', progress = 100, last_error = NULL, locked_at = NULL, updated_at = now()
                            WHERE id = :id AND status = 'RUNNING' AND locked_by = :worker AND attempts = :attempt
                            """)
                    .param("id", job.jobId()).param("worker", workerId).param("attempt", job.attempt()).update();
            if (updated != 1) {
                throw new LeaseLostException(job); // someone else owns it now: roll everything back
            }
            int video = jdbc.sql("""
                            UPDATE video
                            SET status = 'READY', duration_sec = :dur, width = :w, height = :h, hls_path = :hls,
                                ready_at = now(), updated_at = now()
                            WHERE id = :id
                            """)
                    .param("dur", result.durationSec()).param("w", result.width()).param("h", result.height())
                    .param("hls", result.hlsPath()).param("id", job.videoId()).update();
            if (video != 1) {
                throw new LeaseLostException(job); // the video was deleted meanwhile
            }
            jdbc.sql("DELETE FROM rendition WHERE video_id = :id").param("id", job.videoId()).update();
            for (JobResult.RenditionRow r : result.renditions()) {
                jdbc.sql("INSERT INTO rendition (video_id, name, resolution, bandwidth) VALUES (:v, :n, :r, :b)")
                        .param("v", job.videoId()).param("n", r.name()).param("r", r.resolution())
                        .param("b", r.bandwidth()).update();
            }
        });
    }

    @Override
    public void fail(ClaimedJob job, String error, boolean permanent) {
        String message = truncate(error);
        tx.executeWithoutResult(status -> {
            Integer attempts = jdbc.sql("""
                            SELECT attempts FROM transcode_job
                            WHERE id = :id AND status = 'RUNNING' AND locked_by = :worker AND attempts = :attempt
                            FOR UPDATE
                            """)
                    .param("id", job.jobId()).param("worker", workerId).param("attempt", job.attempt())
                    .query(Integer.class).optional().orElse(null);
            if (attempts == null) {
                log.warn("Not recording failure of job {}: lease already lost", job.jobId());
                return;
            }
            if (permanent || attempts >= maxAttempts) {
                failForGood(job.jobId(), job.videoId(), message);
                log.error("Job {} FAILED permanently after {} attempt(s): {}", job.jobId(), attempts, firstLine(message));
            } else {
                Duration backoff = backoffFor(attempts);
                jdbc.sql("""
                                UPDATE transcode_job
                                SET status = 'QUEUED', last_error = :err, locked_at = NULL, locked_by = NULL, progress = 0,
                                    run_after = now() + make_interval(secs => :backoff), updated_at = now()
                                WHERE id = :id
                                """)
                        .param("err", message).param("backoff", backoff.toMillis() / 1000.0).param("id", job.jobId())
                        .update();
                log.warn("Job {} attempt {}/{} failed; retrying in {}s: {}", job.jobId(), attempts, maxAttempts,
                        backoff.toSeconds(), firstLine(message));
            }
        });
    }

    @Override
    public void release(ClaimedJob job) {
        jdbc.sql("""
                        UPDATE transcode_job
                        SET status = 'QUEUED', attempts = GREATEST(attempts - 1, 0), locked_at = NULL, locked_by = NULL,
                            progress = 0, run_after = now(), updated_at = now()
                        WHERE id = :id AND status = 'RUNNING' AND locked_by = :worker AND attempts = :attempt
                        """)
                .param("id", job.jobId()).param("worker", workerId).param("attempt", job.attempt()).update();
        log.info("Released job {} back to the queue", job.jobId());
    }

    /** attempt 1 -> base, attempt 2 -> base*4, ... (15s, 60s with the defaults). */
    Duration backoffFor(int attemptsSoFar) {
        return retryBackoff.multipliedBy((long) Math.pow(4, Math.max(0, attemptsSoFar - 1)));
    }

    private void failForGood(long jobId, UUID videoId, String message) {
        jdbc.sql("""
                        UPDATE transcode_job
                        SET status = 'FAILED', last_error = :err, locked_at = NULL, updated_at = now()
                        WHERE id = :id
                        """)
                .param("err", truncate(message)).param("id", jobId).update();
        jdbc.sql("UPDATE video SET status = 'FAILED', updated_at = now() WHERE id = :v")
                .param("v", videoId).update();
    }

    private static String truncate(String s) {
        if (s == null) return "unknown error";
        return s.length() > 4000 ? s.substring(0, 4000) + "..." : s;
    }

    private static String firstLine(String s) {
        int nl = s.indexOf('\n');
        return nl < 0 ? s : s.substring(0, nl);
    }
}
