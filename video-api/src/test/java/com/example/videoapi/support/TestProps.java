package com.example.videoapi.support;

import com.example.videoapi.config.AppProperties;
import java.time.Duration;
import java.util.List;

/** Hand-built AppProperties for tests that do not start Spring. */
public final class TestProps {

    public static final int PART_SIZE = 10 * 1024 * 1024;

    private TestProps() {}

    public static AppProperties create() {
        return create(50L * 1024 * 1024 * 1024);
    }

    public static AppProperties create(long maxFileSize) {
        return new AppProperties(
                "http://localhost:8080",
                new AppProperties.Storage("s3", new AppProperties.S3("http://s3:8333", "http://localhost:8080",
                        "/storage", "us-east-1", "access", "secret", true, "raw", "hls")),
                new AppProperties.Queue("db"),
                new AppProperties.Upload(PART_SIZE, 20, 200, Duration.ofMinutes(15), maxFileSize),
                new AppProperties.Playback(Duration.ofHours(2), 3, Duration.ofMinutes(30), Duration.ofHours(2), "s3cr3t"),
                new AppProperties.Security("0123456789012345678901234567890123456789", Duration.ofHours(8), "",
                        List.of()),
                new AppProperties.Cleanup(true, Duration.ofMinutes(1), Duration.ofHours(24), Duration.ofDays(7)),
                new AppProperties.Events(Duration.ofSeconds(1), Duration.ofSeconds(15)),
                new AppProperties.Network("", "/nonexistent/ips.txt"));
    }
}
