package com.example.videoapi.security;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.example.videoapi.support.TestProps;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.UUID;
import org.junit.jupiter.api.Test;

class HlsUrlSignerTest {

    private static final UUID VIDEO = UUID.fromString("11111111-2222-3333-4444-555555555555");

    /**
     * Pins the algorithm nginx validates: base64url(md5("{expires}/hls/{videoId}/ {secret}")).
     * The expected value was computed independently (python hashlib), not with this code.
     */
    @Test
    void tokenMatchesIndependentlyComputedNginxSecureLinkValue() {
        assertThat(HlsUrlSigner.token(1_800_000_000L, VIDEO, "s3cr3t")).isEqualTo("uWa6sy0SACTkaRB0Js3djQ");
    }

    @Test
    void signedUrlCarriesTokenAndExpiryInThePathSoRelativePlaylistUrisInheritIt() {
        Clock clock = Clock.fixed(Instant.ofEpochSecond(1_800_000_000L - 3600), ZoneOffset.UTC);
        HlsUrlSigner signer = new HlsUrlSigner(TestProps.create(), clock);

        HlsUrlSigner.SignedUrl url = signer.sign(VIDEO, VIDEO + "/v1/master.m3u8", Duration.ofHours(1));

        assertThat(url.url()).isEqualTo("/hls/uWa6sy0SACTkaRB0Js3djQ/1800000000/" + VIDEO + "/v1/master.m3u8");
        assertThat(url.expiresAt()).isEqualTo(Instant.ofEpochSecond(1_800_000_000L));
    }

    @Test
    void oneTokenCoversEveryFileOfTheVideo() {
        Clock clock = Clock.fixed(Instant.ofEpochSecond(1_000), ZoneOffset.UTC);
        HlsUrlSigner signer = new HlsUrlSigner(TestProps.create(), clock);
        String master = signer.sign(VIDEO, VIDEO + "/v1/master.m3u8", Duration.ofHours(1)).url();
        String thumb = signer.sign(VIDEO, VIDEO + "/v1/thumbnail.jpg", Duration.ofHours(1)).url();
        // identical "/hls/{token}/{expires}/" prefix => the same token authorises both
        assertThat(master.substring(0, master.indexOf(VIDEO.toString())))
                .isEqualTo(thumb.substring(0, thumb.indexOf(VIDEO.toString())));
    }

    @Test
    void differentVideoOrSecretOrExpiryGivesDifferentToken() {
        String base = HlsUrlSigner.token(1_000, VIDEO, "a");
        assertThat(HlsUrlSigner.token(1_001, VIDEO, "a")).isNotEqualTo(base);
        assertThat(HlsUrlSigner.token(1_000, UUID.randomUUID(), "a")).isNotEqualTo(base);
        assertThat(HlsUrlSigner.token(1_000, VIDEO, "b")).isNotEqualTo(base);
    }

    @Test
    void refusesToSignKeysOutsideTheVideoDirectory() {
        HlsUrlSigner signer = new HlsUrlSigner(TestProps.create(), Clock.systemUTC());
        assertThatThrownBy(() -> signer.sign(VIDEO, UUID.randomUUID() + "/v1/master.m3u8", Duration.ofHours(1)))
                .isInstanceOf(IllegalArgumentException.class);
    }
}
