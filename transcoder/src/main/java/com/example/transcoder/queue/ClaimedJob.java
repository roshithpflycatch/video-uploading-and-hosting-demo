package com.example.transcoder.queue;

import java.util.UUID;

/** A job this worker now owns. {@code attempt} is 1-based. */
public record ClaimedJob(long jobId, UUID videoId, int attempt) {}
