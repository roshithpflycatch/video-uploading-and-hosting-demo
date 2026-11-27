package com.example.videoapi.queue;

import com.example.videoapi.domain.TranscodeJob;
import com.example.videoapi.repository.TranscodeJobRepository;
import java.util.UUID;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.stereotype.Component;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;

@Component
@ConditionalOnProperty(name = "app.queue.type", havingValue = "db", matchIfMissing = true)
public class DbJobPublisher implements JobPublisher {

    private final TranscodeJobRepository jobs;

    public DbJobPublisher(TranscodeJobRepository jobs) {
        this.jobs = jobs;
    }

    /** MANDATORY: refuse to run outside the transaction that marks the video UPLOADED. */
    @Override
    @Transactional(propagation = Propagation.MANDATORY)
    public void publish(UUID videoId) {
        jobs.save(new TranscodeJob(videoId));
    }
}
