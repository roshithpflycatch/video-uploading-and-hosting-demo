package com.example.videoapi.storage;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.mock;

import com.example.videoapi.config.AppProperties;
import com.example.videoapi.support.TestProps;
import java.time.Duration;
import org.junit.jupiter.api.Test;
import software.amazon.awssdk.services.s3.S3Client;
import software.amazon.awssdk.services.s3.presigner.S3Presigner;

/** Presigning is pure computation (no network), so the real SDK presigner is exercised here. */
class S3VideoStorageTest {

    private final AppProperties props = TestProps.create();

    private VideoStorage storage(S3Presigner presigner) {
        return new S3VideoStorage(mock(S3Client.class), presigner, props);
    }

    @Test
    void presignedUrlIsSignedForTheBrowserHostAndPrefixedWithTheStoragePath() {
        try (S3Presigner presigner = new S3Config().s3Presigner(props)) {
            VideoStorage.PresignedPart part =
                    storage(presigner).presignUploadPart("raw", "vid/source.mp4", "UP ID+1", 3, Duration.ofMinutes(15));

            String url = part.url();
            assertThat(part.partNumber()).isEqualTo(3);
            // nginx publishes S3 under /storage and strips it again; the prefix is added AFTER signing
            assertThat(url).startsWith("http://localhost:8080/storage/raw/vid/source.mp4?");
            assertThat(url).contains("partNumber=3", "uploadId=UP%20ID%2B1", "X-Amz-Algorithm=AWS4-HMAC-SHA256",
                    "X-Amz-Expires=900", "X-Amz-Signature=");
            // only the Host header is signed, so the browser needs no special headers
            assertThat(url).contains("X-Amz-SignedHeaders=host");
        }
    }

    @Test
    void presignedUrlsCarryNoSdkChecksumParameters() {
        // Regression guard: AWS SDK >= 2.30 adds CRC32 checksum parameters by default, which a browser
        // PUT of arbitrary bytes can never satisfy.
        try (S3Presigner presigner = new S3Config().s3Presigner(props)) {
            String url = storage(presigner).presignUploadPart("raw", "k", "u", 1, Duration.ofMinutes(1)).url().toLowerCase();
            assertThat(url).doesNotContain("checksum");
        }
    }

    @Test
    void presignedUrlsArePerPartAndDiffer() {
        try (S3Presigner presigner = new S3Config().s3Presigner(props)) {
            VideoStorage s = storage(presigner);
            assertThat(s.presignUploadPart("raw", "k", "u", 1, Duration.ofMinutes(1)).url())
                    .isNotEqualTo(s.presignUploadPart("raw", "k", "u", 2, Duration.ofMinutes(1)).url());
        }
    }

    @Test
    void publicPrefixIsOnlyInsertedWhenTheUrlStartsWithThePublicEndpoint() {
        S3VideoStorage s = (S3VideoStorage) storage(mock(S3Presigner.class));
        assertThat(s.withPublicPrefix("http://localhost:8080/raw/a?x=1")).isEqualTo("http://localhost:8080/storage/raw/a?x=1");
        assertThat(s.withPublicPrefix("https://bucket.s3.amazonaws.com/a?x=1")).isEqualTo("https://bucket.s3.amazonaws.com/a?x=1");
    }
}
