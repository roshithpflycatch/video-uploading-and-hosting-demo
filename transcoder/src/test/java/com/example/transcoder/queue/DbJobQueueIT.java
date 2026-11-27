package com.example.transcoder.queue;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.junit.jupiter.api.Assertions.assertTimeoutPreemptively;

import java.sql.Connection;
import java.sql.Statement;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.Callable;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.stream.Collectors;
import javax.sql.DataSource;
import org.flywaydb.core.Flyway;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.springframework.transaction.support.TransactionTemplate;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;
import org.testcontainers.postgresql.PostgreSQLContainer;

/**
 * Real PostgreSQL. The schema comes from video-api's Flyway migrations (single source of truth), so this
 * also guards against the two services drifting apart.
 */
@Testcontainers
class DbJobQueueIT {

    @Container
    static final PostgreSQLContainer POSTGRES = new PostgreSQLContainer("postgres:16-alpine");

    static DataSource ds;
    static JdbcClient jdbc;
    static TransactionTemplate tx;

    @BeforeAll
    static void migrate() {
        ds = new DriverManagerDataSource(POSTGRES.getJdbcUrl(), POSTGRES.getUsername(), POSTGRES.getPassword());
        Flyway.configure().dataSource(ds)
                .locations("filesystem:../video-api/src/main/resources/db/migration")
                .load().migrate();
        jdbc = JdbcClient.create(ds);
        tx = new TransactionTemplate(new DataSourceTransactionManager(ds));
    }

    @BeforeEach
    void clean() {
        jdbc.sql("TRUNCATE video CASCADE").update();
    }

    private DbJobQueue queue(String worker) {
        return new DbJobQueue(jdbc, tx, worker, 3, Duration.ofSeconds(15), Duration.ofSeconds(45));
    }

    /** @return {jobId, videoId} */
    private Object[] enqueue() {
        UUID video = UUID.randomUUID();
        jdbc.sql("""
                INSERT INTO video (id, owner, title, status, size_bytes, part_size, raw_key)
                VALUES (:id, 'u', 't', 'UPLOADED', 100, 10485760, 'k')""").param("id", video).update();
        long job = jdbc.sql("INSERT INTO transcode_job (video_id) VALUES (:v) RETURNING id").param("v", video)
                .query(Long.class).single();
        return new Object[] {job, video};
    }

    private String jobStatus(long id) {
        return jdbc.sql("SELECT status FROM transcode_job WHERE id = :id").param("id", id).query(String.class).single();
    }

    private String videoStatus(Object video) {
        return jdbc.sql("SELECT status FROM video WHERE id = :id").param("id", video).query(String.class).single();
    }

    private int attempts(long id) {
        return jdbc.sql("SELECT attempts FROM transcode_job WHERE id = :id").param("id", id).query(Integer.class).single();
    }

    // ---------------------------------------------------------------------------- acceptance #8
    @Test
    void twoWorkersDrainTheQueueWithoutEverClaimingTheSameJobTwice() throws Exception {
        int total = 200;
        for (int i = 0; i < total; i++) enqueue();
        DbJobQueue a = queue("worker-a");
        DbJobQueue b = queue("worker-b");

        CountDownLatch start = new CountDownLatch(1);
        ExecutorService pool = Executors.newFixedThreadPool(2);
        try {
            Future<List<ClaimedJob>> fa = pool.submit(drainLoop(a, start));
            Future<List<ClaimedJob>> fb = pool.submit(drainLoop(b, start));
            start.countDown(); // release both at the same instant
            List<ClaimedJob> byA = fa.get();
            List<ClaimedJob> byB = fb.get();

            Set<Long> idsA = byA.stream().map(ClaimedJob::jobId).collect(Collectors.toSet());
            Set<Long> idsB = byB.stream().map(ClaimedJob::jobId).collect(Collectors.toSet());
            Set<Long> overlap = new HashSet<>(idsA);
            overlap.retainAll(idsB);

            assertThat(overlap).as("jobs claimed by BOTH workers").isEmpty();
            assertThat(byA.size() + byB.size()).as("no job claimed twice by the same worker either").isEqualTo(total);
            assertThat(idsA.size() + idsB.size()).isEqualTo(total);
            // the database agrees about who owns what
            assertThat(jdbc.sql("SELECT count(*) FROM transcode_job WHERE status = 'RUNNING' AND locked_by = 'worker-a'")
                    .query(Integer.class).single()).isEqualTo(idsA.size());
            assertThat(jdbc.sql("SELECT count(*) FROM transcode_job WHERE status = 'RUNNING' AND locked_by = 'worker-b'")
                    .query(Integer.class).single()).isEqualTo(idsB.size());
            assertThat(jdbc.sql("SELECT count(*) FROM transcode_job WHERE attempts <> 1").query(Integer.class).single()).isZero();
            System.out.printf("worker-a claimed %d, worker-b claimed %d of %d%n", idsA.size(), idsB.size(), total);
            assertThat(idsA).as("both replicas should have taken part").isNotEmpty();
            assertThat(idsB).as("both replicas should have taken part").isNotEmpty();
        } finally {
            pool.shutdownNow();
        }
    }

    private static Callable<List<ClaimedJob>> drainLoop(DbJobQueue q, CountDownLatch start) {
        return () -> {
            start.await();
            List<ClaimedJob> mine = new ArrayList<>();
            while (true) {
                List<ClaimedJob> got = q.claim(2);
                if (got.isEmpty()) return mine;
                mine.addAll(got);
            }
        };
    }

    @Test
    void rowsLockedByAnotherTransactionAreSkippedNotWaitedFor() throws Exception {
        long locked = (long) enqueue()[0];
        long free1 = (long) enqueue()[0];
        long free2 = (long) enqueue()[0];

        try (Connection other = ds.getConnection()) {
            other.setAutoCommit(false);
            try (Statement st = other.createStatement()) {
                st.execute("SELECT id FROM transcode_job WHERE id = " + locked + " FOR UPDATE"); // held, uncommitted
            }
            // Without SKIP LOCKED this call would block until `other` finishes; with it, it returns at once.
            List<ClaimedJob> claimed = assertTimeoutPreemptively(Duration.ofSeconds(10), () -> queue("w").claim(10));

            assertThat(claimed).extracting(ClaimedJob::jobId).containsExactlyInAnyOrder(free1, free2);
            other.rollback();
        }
        assertThat(queue("w").claim(10)).extracting(ClaimedJob::jobId).containsExactly(locked);
    }

    // ---------------------------------------------------------------------------- acceptance #7
    @Test
    void aJobWhoseWorkerDiedIsReclaimedOnceItsLeaseExpires() {
        Object[] j = enqueue();
        long id = (long) j[0];
        ClaimedJob first = queue("worker-that-dies").claim(1).get(0);
        assertThat(first.attempt()).isEqualTo(1);
        assertThat(videoStatus(j[1])).isEqualTo("PROCESSING");

        // heartbeat still fresh => nobody else may take it
        assertThat(queue("replacement").claim(5)).isEmpty();

        // the worker is killed: its heartbeat stops. Simulate the lease running out.
        jdbc.sql("UPDATE transcode_job SET locked_at = now() - interval '5 minutes' WHERE id = :id").param("id", id).update();

        List<ClaimedJob> retried = queue("replacement").claim(5);
        assertThat(retried).hasSize(1);
        assertThat(retried.get(0).jobId()).isEqualTo(id);
        assertThat(retried.get(0).attempt()).isEqualTo(2);
        assertThat(jdbc.sql("SELECT locked_by FROM transcode_job WHERE id = :id").param("id", id).query(String.class).single())
                .isEqualTo("replacement");
    }

    @Test
    void aJobThatKeepsKillingItsWorkerEventuallyFailsInsteadOfLoopingForever() {
        Object[] j = enqueue();
        long id = (long) j[0];
        jdbc.sql("UPDATE transcode_job SET status='RUNNING', attempts=3, locked_by='dead', locked_at = now() - interval '1 hour' WHERE id=:id")
                .param("id", id).update();

        assertThat(queue("w").claim(5)).isEmpty();

        assertThat(jobStatus(id)).isEqualTo("FAILED");
        assertThat(videoStatus(j[1])).isEqualTo("FAILED");
        assertThat(jdbc.sql("SELECT last_error FROM transcode_job WHERE id=:id").param("id", id).query(String.class).single())
                .contains("giving up");
    }

    @Test
    void theOldWorkerCannotHeartbeatOrCompleteAfterAReplacementTookOver() {
        Object[] j = enqueue();
        long id = (long) j[0];
        DbJobQueue old = queue("old");
        ClaimedJob oldClaim = old.claim(1).get(0);
        jdbc.sql("UPDATE transcode_job SET locked_at = now() - interval '5 minutes' WHERE id = :id").param("id", id).update();
        ClaimedJob newClaim = queue("new").claim(1).get(0);

        assertThat(old.heartbeat(oldClaim, 50)).as("old owner lost the lease").isFalse();
        assertThat(queue("new").heartbeat(newClaim, 10)).isTrue();
        assertThatThrownBy(() -> old.complete(oldClaim, result(j[1])))
                .isInstanceOf(JobQueue.LeaseLostException.class);
        assertThat(videoStatus(j[1])).isEqualTo("PROCESSING"); // the stale worker's result was NOT applied
    }

    // ---------------------------------------------------------------------------- retries
    @Test
    void failuresAreRetriedWithGrowingBackoffThenFailForGoodAfterThreeAttempts() {
        Object[] j = enqueue();
        long id = (long) j[0];
        DbJobQueue q = queue("w");

        // attempt 1 fails -> back in the queue, ~15 s from now
        ClaimedJob c1 = q.claim(1).get(0);
        q.fail(c1, "boom 1", false);
        assertThat(jobStatus(id)).isEqualTo("QUEUED");
        assertThat(attempts(id)).isEqualTo(1);
        assertThat(secondsUntilRunnable(id)).isBetween(10L, 16L);
        assertThat(videoStatus(j[1])).isEqualTo("PROCESSING"); // still "in progress": a retry is pending
        assertThat(q.claim(5)).as("not runnable until the backoff elapsed").isEmpty();

        // attempt 2 fails -> ~60 s
        makeRunnableNow(id);
        ClaimedJob c2 = q.claim(1).get(0);
        assertThat(c2.attempt()).isEqualTo(2);
        q.fail(c2, "boom 2", false);
        assertThat(secondsUntilRunnable(id)).isBetween(55L, 61L);

        // attempt 3 fails -> FAILED, error saved, video FAILED
        makeRunnableNow(id);
        ClaimedJob c3 = q.claim(1).get(0);
        assertThat(c3.attempt()).isEqualTo(3);
        q.fail(c3, "boom 3", false);
        assertThat(jobStatus(id)).isEqualTo("FAILED");
        assertThat(videoStatus(j[1])).isEqualTo("FAILED");
        assertThat(jdbc.sql("SELECT last_error FROM transcode_job WHERE id=:id").param("id", id).query(String.class).single())
                .isEqualTo("boom 3");
        makeRunnableNow(id);
        assertThat(q.claim(5)).as("a FAILED job is never picked up again").isEmpty();
    }

    @Test
    void permanentFailuresSkipTheRetries() {
        Object[] j = enqueue();
        DbJobQueue q = queue("w");
        q.fail(q.claim(1).get(0), "not a video", true);

        assertThat(jobStatus((long) j[0])).isEqualTo("FAILED");
        assertThat(attempts((long) j[0])).isEqualTo(1);
        assertThat(videoStatus(j[1])).isEqualTo("FAILED");
    }

    @Test
    void releasingAJobHandsItBackWithoutConsumingAnAttempt() {
        Object[] j = enqueue();
        DbJobQueue q = queue("w");
        ClaimedJob c = q.claim(1).get(0);

        q.release(c);

        assertThat(jobStatus((long) j[0])).isEqualTo("QUEUED");
        assertThat(attempts((long) j[0])).isZero();
        assertThat(queue("other").claim(1)).hasSize(1).first().extracting(ClaimedJob::attempt).isEqualTo(1);
    }

    // ---------------------------------------------------------------------------- bookkeeping
    @Test
    void heartbeatExtendsTheLeaseAndRecordsProgress() {
        Object[] j = enqueue();
        long id = (long) j[0];
        DbJobQueue q = queue("w");
        ClaimedJob c = q.claim(1).get(0);
        jdbc.sql("UPDATE transcode_job SET locked_at = now() - interval '30 seconds' WHERE id = :id").param("id", id).update();

        assertThat(q.heartbeat(c, 42)).isTrue();

        assertThat(jdbc.sql("SELECT progress FROM transcode_job WHERE id=:id").param("id", id).query(Integer.class).single()).isEqualTo(42);
        assertThat(jdbc.sql("SELECT locked_at > now() - interval '5 seconds' FROM transcode_job WHERE id=:id").param("id", id)
                .query(Boolean.class).single()).isTrue();
    }

    @Test
    void completeMarksTheVideoReadyAndStoresTheRenditionsAtomically() {
        Object[] j = enqueue();
        DbJobQueue q = queue("w");
        ClaimedJob c = q.claim(1).get(0);

        q.complete(c, result(j[1]));

        assertThat(jobStatus((long) j[0])).isEqualTo("DONE");
        assertThat(videoStatus(j[1])).isEqualTo("READY");
        assertThat(jdbc.sql("SELECT hls_path FROM video WHERE id=:id").param("id", j[1]).query(String.class).single())
                .isEqualTo(j[1] + "/v1/");
        assertThat(jdbc.sql("SELECT duration_sec FROM video WHERE id=:id").param("id", j[1]).query(Double.class).single()).isEqualTo(20.0);
        assertThat(jdbc.sql("SELECT ready_at IS NOT NULL FROM video WHERE id=:id").param("id", j[1]).query(Boolean.class).single()).isTrue();
        List<String> renditions = jdbc.sql("SELECT name || ':' || resolution || ':' || bandwidth FROM rendition WHERE video_id=:id ORDER BY bandwidth")
                .param("id", j[1]).query(String.class).list();
        assertThat(renditions).containsExactly("360p:640x360:1020800", "720p:1280x720:3220800");
        assertThat(jdbc.sql("SELECT progress FROM transcode_job WHERE id=:id").param("id", j[0]).query(Integer.class).single()).isEqualTo(100);

        assertThatThrownBy(() -> q.complete(c, result(j[1]))).as("completing twice").isInstanceOf(JobQueue.LeaseLostException.class);
    }

    @Test
    void aVideoCanOnlyHaveOneActiveJob() {
        Object[] j = enqueue();
        assertThatThrownBy(() -> jdbc.sql("INSERT INTO transcode_job (video_id) VALUES (:v)").param("v", j[1]).update())
                .hasMessageContaining("uq_job_active_per_video");
    }

    @Test
    void jobsAreClaimedOldestFirst() {
        List<Long> ids = Collections.synchronizedList(new ArrayList<>());
        for (int i = 0; i < 5; i++) ids.add((long) enqueue()[0]);
        assertThat(queue("w").claim(3)).extracting(ClaimedJob::jobId).containsExactlyElementsOf(ids.subList(0, 3));
    }

    // ---------------------------------------------------------------------------- helpers
    private static JobResult result(Object videoId) {
        return new JobResult(20.0, 1920, 1080, videoId + "/v1/", List.of(
                new JobResult.RenditionRow("360p", "640x360", 1020800),
                new JobResult.RenditionRow("720p", "1280x720", 3220800)));
    }

    private long secondsUntilRunnable(long id) {
        return jdbc.sql("SELECT EXTRACT(EPOCH FROM (run_after - now()))::bigint FROM transcode_job WHERE id=:id")
                .param("id", id).query(Long.class).single();
    }

    private void makeRunnableNow(long id) {
        jdbc.sql("UPDATE transcode_job SET run_after = now() - interval '1 second' WHERE id=:id").param("id", id).update();
    }
}
