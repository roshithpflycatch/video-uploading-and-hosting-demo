package com.example.videoapi.config;

import jakarta.validation.Valid;
import jakarta.validation.constraints.Min;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.NotNull;
import java.time.Duration;
import java.util.List;
import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.validation.annotation.Validated;

/** All tunables of the application, bound from the {@code app.*} namespace. */
@Validated
@ConfigurationProperties(prefix = "app")
public record AppProperties(
        @NotBlank String publicBaseUrl,
        @Valid @NotNull Storage storage,
        @Valid @NotNull Queue queue,
        @Valid @NotNull Upload upload,
        @Valid @NotNull Playback playback,
        @Valid @NotNull Security security,
        @Valid @NotNull Cleanup cleanup,
        @Valid @NotNull Events events) {

    public record Storage(@NotBlank String type, @Valid @NotNull S3 s3) {}

    public record S3(
            String endpoint,
            String publicEndpoint,
            String publicPathPrefix,
            @NotBlank String region,
            @NotBlank String accessKey,
            @NotBlank String secretKey,
            boolean pathStyle,
            @NotBlank String rawBucket,
            @NotBlank String hlsBucket) {}

    public record Queue(@NotBlank String type) {}

    public record Upload(
            @Min(5 * 1024 * 1024) int partSize,
            @Min(1) int initialPartUrls,
            @Min(1) int maxPartUrlsPerRequest,
            @NotNull Duration presignTtl,
            @Min(1) long maxFileSize) {}

    public record Playback(
            @NotNull Duration minTtl,
            @Min(1) double durationMultiplier,
            @NotNull Duration extraTtl,
            @NotNull Duration thumbnailTtl,
            @NotBlank String hlsSigningSecret) {}

    public record Security(
            @NotBlank String jwtSecret,
            @NotNull Duration jwtTtl,
            String corsAllowedOrigins,
            @NotNull List<DemoUser> users) {
        public record DemoUser(@NotBlank String username, @NotBlank String password, @NotNull List<String> roles) {}
    }

    public record Cleanup(boolean enabled, @NotNull Duration interval, @NotNull Duration abandonAfter, @NotNull Duration rawRetention) {}

    public record Events(@NotNull Duration pollInterval, @NotNull Duration heartbeatInterval) {}
}
