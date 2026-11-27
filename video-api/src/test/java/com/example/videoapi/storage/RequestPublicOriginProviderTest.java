package com.example.videoapi.storage;

import static org.assertj.core.api.Assertions.assertThat;

import java.util.Optional;
import org.junit.jupiter.api.Test;
import org.springframework.mock.web.MockHttpServletRequest;

class RequestPublicOriginProviderTest {

    private static MockHttpServletRequest request(String scheme, String host, int port) {
        MockHttpServletRequest r = new MockHttpServletRequest("POST", "/api/videos");
        r.setScheme(scheme);
        r.setServerName(host);
        r.setServerPort(port);
        return r;
    }

    @Test
    void originIsSchemeHostAndPortWithoutPathOrQuery() {
        MockHttpServletRequest r = request("http", "192.168.1.20", 8080);
        r.setQueryString("x=1");
        assertThat(RequestPublicOriginProvider.originOf(r)).contains("http://192.168.1.20:8080");
    }

    @Test
    void defaultPortsAreOmittedBecauseBrowsersOmitThemFromTheHostHeader() {
        assertThat(RequestPublicOriginProvider.originOf(request("https", "video.example.com", 443)))
                .contains("https://video.example.com");
        assertThat(RequestPublicOriginProvider.originOf(request("http", "nas.local", 80))).contains("http://nas.local");
    }

    @Test
    void hostnamesAndIpv6AreAccepted() {
        assertThat(RequestPublicOriginProvider.originOf(request("http", "my-laptop.local", 8080)))
                .contains("http://my-laptop.local:8080");
        assertThat(RequestPublicOriginProvider.originOf(request("http", "[fd00::1]", 8080)))
                .contains("http://[fd00::1]:8080");
    }

    @Test
    void garbageHostsAreRefusedRatherThanSignedFor() {
        for (String bad : new String[] {"evil.com/x", "a b", "x@y", "ho$t", "<script>"}) {
            Optional<String> origin = RequestPublicOriginProvider.originOf(request("http", bad, 8080));
            assertThat(origin).as(bad).isEmpty();
        }
    }
}
