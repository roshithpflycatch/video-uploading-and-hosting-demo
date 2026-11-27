package com.example.transcoder.config;

import jakarta.validation.Valid;
import jakarta.validation.constraints.Min;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.NotEmpty;
import jakarta.validation.constraints.NotNull;
import java.nio.file.Path;
import java.time.Duration;
import java.util.List;
import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.validation.annotation.Validated;

@Validated
@ConfigurationProperties(prefix = "transcoder")
public record TranscoderProperties(
        @NotBlank String workerId,
        @Min(0) int concurrency,
        @NotNull Duration pollInterval,
        @Min(1) int maxAttempts,
        @NotNull Duration retryBackoff,
        @NotNull Duration lease,
        @NotNull Duration heartbeatInterval,
        @NotNull Path workDir,
        @NotBlank String outputVersion,
        @Valid @NotNull Ffmpeg ffmpeg,
        @NotEmpty List<@Valid Rung> ladder,
        @Valid @NotNull S3 s3) {

    /** Effective parallelism: configured value, or CPU cores / 2 (at least 1). */
    public int effectiveConcurrency() {
        return concurrency > 0 ? concurrency : Math.max(1, Runtime.getRuntime().availableProcessors() / 2);
    }

    public record Ffmpeg(@NotBlank String ffmpegPath, @NotBlank String ffprobePath, @NotBlank String preset,
                         @Min(1) int segmentSeconds, @Min(32) int audioKbps) {}

    /** One step of the bitrate ladder. */
    public record Rung(@NotBlank String name, @Min(64) int height, @Min(100) int videoKbps) {}

    public record S3(String endpoint, @NotBlank String region, @NotBlank String accessKey, @NotBlank String secretKey,
                     boolean pathStyle, @NotBlank String rawBucket, @NotBlank String hlsBucket) {}
}
