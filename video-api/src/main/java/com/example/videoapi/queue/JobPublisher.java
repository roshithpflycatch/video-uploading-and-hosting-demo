package com.example.videoapi.queue;

import java.util.UUID;

/**
 * Port for handing work to the transcoder. The DB adapter inserts a row into transcode_job in
 * the CALLER'S transaction (so "UPLOADED" and "job exists" commit atomically). A broker-based
 * adapter (RabbitMQ, SQS...) would implement this same interface - ideally via a transactional
 * outbox, to preserve that atomicity.
 */
public interface JobPublisher {
    void publish(UUID videoId);
}
