package com.example.videoapi.security;

import static org.assertj.core.api.Assertions.assertThat;

import com.example.videoapi.config.AppProperties;
import com.example.videoapi.support.TestProps;
import java.util.List;
import org.junit.jupiter.api.Test;

class AllowedOriginsTest {

    private static AppProperties withOrigins(String publicBase, String extra) {
        AppProperties p = TestProps.create();
        return new AppProperties(publicBase, p.storage(), p.queue(), p.upload(), p.playback(),
                new AppProperties.Security(p.security().jwtSecret(), p.security().jwtTtl(), extra, List.of()),
                p.cleanup(), p.events(), p.network());
    }

    @Test
    void publicOriginIsAlwaysAllowed() {
        assertThat(SecurityConfig.allowedOrigins(withOrigins("http://localhost:8080", "")))
                .containsExactly("http://localhost:8080");
    }

    @Test
    void autoModeAddsNoFixedOrigin() {
        // "auto" derives the origin from each request, so there is nothing to whitelist
        assertThat(SecurityConfig.allowedOrigins(withOrigins("auto", ""))).isEmpty();
        assertThat(SecurityConfig.allowedOrigins(withOrigins("AUTO", "http://localhost:4200"))).containsExactly("http://localhost:4200");
    }

    @Test
    void configuredExtrasAreAddedWithoutDuplicates() {
        assertThat(SecurityConfig.allowedOrigins(withOrigins("http://localhost:8080/", "http://localhost:4200, http://localhost:8080")))
                .containsExactly("http://localhost:4200", "http://localhost:8080");
    }
}
