package com.example.transcoder.queue;

import java.util.List;

/**
 * Port for the work queue. The DB adapter ({@link DbJobQueue}) uses the transcode_job table with
 * {@code SELECT ... FOR UPDATE SKIP LOCKED}; a broker adapter (RabbitMQ, SQS) could replace it.
 */
public interface JobQueue {

    /** Atomically claims up to {@code limit} runnable jobs (queued, or running with an expired lease). */
    List<ClaimedJob> claim(int limit);

    /**
     * Extends the lease and records progress (0..100).
     *
     * @return false if this worker no longer owns the job (lease lost, job deleted): stop working on it
     */
    boolean heartbeat(ClaimedJob job, int progress);

    /** Marks the video READY, stores renditions, finishes the job. @throws LeaseLostException if no longer owner */
    void complete(ClaimedJob job, JobResult result);

    /** Records a failure: re-queue with backoff, or FAIL for good after max attempts / when permanent. */
    void fail(ClaimedJob job, String error, boolean permanent);

    /** Gives the job back untouched (graceful shutdown): does not consume an attempt. */
    void release(ClaimedJob job);

    class LeaseLostException extends RuntimeException {
        public LeaseLostException(ClaimedJob job) {
            super("Lease on job " + job.jobId() + " was lost");
        }
    }
}
