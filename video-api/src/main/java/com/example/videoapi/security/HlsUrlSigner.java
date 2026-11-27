package com.example.videoapi.security;

import com.example.videoapi.config.AppProperties;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.Base64;
import java.util.UUID;
import org.springframework.stereotype.Component;

/**
 * Mints URLs for nginx's {@code secure_link_md5}. One token covers a whole directory
 * ({@code /hls/<videoId>/}), so master playlist, rendition playlists, init segments and media
 * segments all authorise with the same token.
 *
 * <p>The token travels in the PATH, not the query string, so that the relative URIs inside HLS
 * playlists inherit it automatically:
 * <pre>/hls/{token}/{expires}/{videoId}/v1/master.m3u8</pre>
 *
 * <p>nginx recomputes {@code base64url(md5("{expires}/hls/{videoId}/ {secret}"))}.
 */
@Component
public class HlsUrlSigner {

    private final String secret;
    private final Clock clock;

    public HlsUrlSigner(AppProperties props, Clock clock) {
        this.secret = props.playback().hlsSigningSecret();
        this.clock = clock;
    }

    /** @param keyInBucket object key inside the HLS bucket; must start with "{videoId}/" */
    public SignedUrl sign(UUID videoId, String keyInBucket, Duration ttl) {
        String prefix = videoId + "/";
        if (!keyInBucket.startsWith(prefix)) {
            throw new IllegalArgumentException("key must live under " + prefix);
        }
        Instant expiresAt = clock.instant().plus(ttl);
        long expires = expiresAt.getEpochSecond();
        return new SignedUrl("/hls/" + token(expires, videoId, secret) + "/" + expires + "/" + keyInBucket, expiresAt);
    }

    public static String token(long expiresEpochSeconds, UUID videoId, String secret) {
        String payload = expiresEpochSeconds + "/hls/" + videoId + "/ " + secret;
        try {
            byte[] md5 = MessageDigest.getInstance("MD5").digest(payload.getBytes(StandardCharsets.UTF_8));
            return Base64.getUrlEncoder().withoutPadding().encodeToString(md5);
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException(e);
        }
    }

    public record SignedUrl(String url, Instant expiresAt) {}
}
