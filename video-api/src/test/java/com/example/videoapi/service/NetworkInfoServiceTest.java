package com.example.videoapi.service;

import static org.assertj.core.api.Assertions.assertThat;

import com.example.videoapi.config.AppProperties;
import com.example.videoapi.support.TestProps;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class NetworkInfoServiceTest {

    private static NetworkInfoService service(String hostIps, String file) {
        AppProperties p = TestProps.create();
        return new NetworkInfoService(new AppProperties(p.publicBaseUrl(), p.storage(), p.queue(), p.upload(),
                p.playback(), p.security(), p.cleanup(), p.events(), new AppProperties.Network(hostIps, file)));
    }

    @Test
    void urlsReuseTheSchemeAndPortTheBrowserUsed() {
        assertThat(NetworkInfoService.urlsFor("http://localhost:8080", List.of("192.168.1.20", "10.0.0.5")))
                .containsExactly("http://192.168.1.20:8080", "http://10.0.0.5:8080");
        assertThat(NetworkInfoService.urlsFor("https://video.example.com", List.of("192.168.1.20")))
                .containsExactly("https://192.168.1.20"); // default port: none shown
        assertThat(NetworkInfoService.urlsFor("http://localhost:9090", List.of("fd00::1")))
                .containsExactly("http://[fd00::1]:9090");
    }

    @Test
    void onlyAddressesAnotherDeviceCanUseAreKept() {
        assertThat(NetworkInfoService.parse(List.of("192.168.1.20", "127.0.0.1", "169.254.3.4", "0.0.0.0", "999.1.1.1",
                "::1", "fe80::1", "fd00::1", "  10.0.0.5  ", "", "# comment", "not-an-ip", "192.168.1.20")))
                .containsExactly("192.168.1.20", "fd00::1", "10.0.0.5");
    }

    @Test
    void hostIpsEnvOverridesTheDetectedFile(@TempDir Path dir) throws Exception {
        Path file = dir.resolve("ips.txt");
        Files.writeString(file, "192.168.1.99\n");

        var info = service("10.1.1.1, 10.2.2.2", file.toString()).describe("http://localhost:8080");

        assertThat(info.source()).isEqualTo("env");
        assertThat(info.networkUrls()).containsExactly("http://10.1.1.1:8080", "http://10.2.2.2:8080");
    }

    @Test
    void theSidecarFileIsUsedWhenNoEnvIsSet(@TempDir Path dir) throws Exception {
        Path file = dir.resolve("ips.txt");
        Files.writeString(file, "192.168.1.20\n172.20.10.3\n");

        var info = service("", file.toString()).describe("http://192.168.1.20:8080");

        assertThat(info.source()).isEqualTo("detected");
        assertThat(info.currentUrl()).isEqualTo("http://192.168.1.20:8080");
        assertThat(info.networkUrls()).containsExactly("http://192.168.1.20:8080", "http://172.20.10.3:8080");
    }

    @Test
    void nothingKnownGivesAnEmptyListNotAnError(@TempDir Path dir) {
        var info = service("", dir.resolve("missing.txt").toString()).describe("http://localhost:8080");

        assertThat(info.source()).isEqualTo("none");
        assertThat(info.networkUrls()).isEmpty();
    }
}
