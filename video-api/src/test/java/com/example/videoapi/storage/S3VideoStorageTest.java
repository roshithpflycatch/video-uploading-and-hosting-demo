package com.example.videoapi.storage;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.Mockito.mock;

import com.example.videoapi.config.AppProperties;
import com.example.videoapi.support.TestProps;
import java.time.Duration;
import java.util.Optional;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.jupiter.api.Test;
import software.amazon.awssdk.services.s3.S3Client;

/** Presigning is pure computation (no network), so the real SDK presigner is exercised here. */
class S3VideoStorageTest {

    private final AppProperties props = TestProps.create();
    private final PresignerFactory factory = endpoint -> S3Config.presigner(props.storage().s3(), endpoint);

    private S3VideoStorage storage(AppProperties p, PublicOriginProvider origins) {
        return new S3VideoStorage(mock(S3Client.class), endpoint -> S3Config.presigner(p.storage().s3(), endpoint),
                origins, p);
    }

    private S3VideoStorage fixed() {
        return storage(props, Optional::empty);
    }

    /** "auto" mode: the public endpoint is whatever the current request says. */
    private S3VideoStorage auto(AtomicReference<String> currentOrigin) {
        AppProperties p = TestProps.create();
        AppProperties.S3 s3 = p.storage().s3();
        AppProperties autoProps = new AppProperties(p.publicBaseUrl(),
                new AppProperties.Storage("s3", new AppProperties.S3(s3.endpoint(), "auto", s3.publicPathPrefix(),
                        s3.region(), s3.accessKey(), s3.secretKey(), s3.pathStyle(), s3.rawBucket(), s3.hlsBucket())),
                p.queue(), p.upload(), p.playback(), p.security(), p.cleanup(), p.events(), p.network());
        return storage(autoProps, () -> Optional.ofNullable(currentOrigin.get()));
    }

    @Test
    void presignedUrlIsSignedForTheBrowserHostAndPrefixedWithTheStoragePath() {
        VideoStorage.PresignedPart part = fixed().presignUploadPart("raw", "vid/source.mp4", "UP ID+1", 3, Duration.ofMinutes(15));

        String url = part.url();
        assertThat(part.partNumber()).isEqualTo(3);
        // nginx publishes S3 under /storage and strips it again; the prefix is added AFTER signing
        assertThat(url).startsWith("http://localhost:8080/storage/raw/vid/source.mp4?");
        assertThat(url).contains("partNumber=3", "uploadId=UP%20ID%2B1", "X-Amz-Algorithm=AWS4-HMAC-SHA256",
                "X-Amz-Expires=900", "X-Amz-Signature=");
        // only the Host header is signed, so the browser needs no special headers
        assertThat(url).contains("X-Amz-SignedHeaders=host");
    }

    @Test
    void presignedUrlsCarryNoSdkChecksumParameters() {
        // Regression guard: AWS SDK >= 2.30 adds CRC32 checksum parameters by default, which a browser
        // PUT of arbitrary bytes can never satisfy.
        String url = fixed().presignUploadPart("raw", "k", "u", 1, Duration.ofMinutes(1)).url().toLowerCase();
        assertThat(url).doesNotContain("checksum");
    }

    @Test
    void presignedUrlsArePerPartAndDiffer() {
        S3VideoStorage s = fixed();
        assertThat(s.presignUploadPart("raw", "k", "u", 1, Duration.ofMinutes(1)).url())
                .isNotEqualTo(s.presignUploadPart("raw", "k", "u", 2, Duration.ofMinutes(1)).url());
    }

    @Test
    void autoModeSignsForWhicheverAddressTheBrowserUsed() {
        AtomicReference<String> origin = new AtomicReference<>("http://localhost:8080");
        S3VideoStorage s = auto(origin);

        String onLaptop = s.presignUploadPart("raw", "k", "u", 1, Duration.ofMinutes(1)).url();
        origin.set("http://192.168.1.20:8080");
        String onPhone = s.presignUploadPart("raw", "k", "u", 1, Duration.ofMinutes(1)).url();
        origin.set("https://video.example.com");
        String onDomain = s.presignUploadPart("raw", "k", "u", 1, Duration.ofMinutes(1)).url();

        assertThat(onLaptop).startsWith("http://localhost:8080/storage/raw/k?");
        assertThat(onPhone).startsWith("http://192.168.1.20:8080/storage/raw/k?");
        assertThat(onDomain).startsWith("https://video.example.com/storage/raw/k?");
        // the host is part of what is signed, so each origin gets its own signature
        assertThat(sig(onLaptop)).isNotEqualTo(sig(onPhone)).isNotEqualTo(sig(onDomain));
    }

    @Test
    void autoModeRefusesToGuessWhenThereIsNoRequest() {
        S3VideoStorage s = auto(new AtomicReference<>(null));
        assertThatThrownBy(() -> s.presignUploadPart("raw", "k", "u", 1, Duration.ofMinutes(1)))
                .isInstanceOf(StorageException.class).hasMessageContaining("PUBLIC_BASE_URL");
    }

    @Test
    void publicPrefixIsOnlyInsertedWhenTheUrlStartsWithTheOrigin() {
        S3VideoStorage s = fixed();
        assertThat(s.withPublicPrefix("http://localhost:8080/raw/a?x=1", "http://localhost:8080"))
                .isEqualTo("http://localhost:8080/storage/raw/a?x=1");
        assertThat(s.withPublicPrefix("https://bucket.s3.amazonaws.com/a?x=1", "http://localhost:8080"))
                .isEqualTo("https://bucket.s3.amazonaws.com/a?x=1");
        assertThat(s.withPublicPrefix("https://bucket.s3.amazonaws.com/a?x=1", "")).isEqualTo("https://bucket.s3.amazonaws.com/a?x=1");
    }

    private static String sig(String url) {
        return url.replaceAll(".*X-Amz-Signature=", "");
    }
}
