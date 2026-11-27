package com.example.videoapi.storage;

import jakarta.servlet.http.HttpServletRequest;
import java.util.Optional;
import java.util.regex.Pattern;
import org.springframework.stereotype.Component;
import org.springframework.web.context.request.RequestAttributes;
import org.springframework.web.context.request.RequestContextHolder;
import org.springframework.web.context.request.ServletRequestAttributes;
import org.springframework.web.servlet.support.ServletUriComponentsBuilder;

/**
 * Derives the public origin from the current request. nginx forwards the browser's Host as
 * {@code X-Forwarded-Host} (and the scheme as {@code X-Forwarded-Proto}); Spring's forwarded-header handling
 * (server.forward-headers-strategy=framework) already applies them to the request.
 */
@Component
public class RequestPublicOriginProvider implements PublicOriginProvider {

    /** http(s)://hostname-or-ipv4[:port] or http(s)://[ipv6][:port]; anything else is refused. */
    private static final Pattern SANE_ORIGIN = Pattern.compile(
            "^https?://(?:[A-Za-z0-9](?:[A-Za-z0-9.-]{0,251}[A-Za-z0-9])?|\\[[0-9A-Fa-f:.]+])(?::\\d{1,5})?$");

    @Override
    public Optional<String> currentOrigin() {
        RequestAttributes attrs = RequestContextHolder.getRequestAttributes();
        if (!(attrs instanceof ServletRequestAttributes servlet)) {
            return Optional.empty();
        }
        return originOf(servlet.getRequest());
    }

    static Optional<String> originOf(HttpServletRequest request) {
        try {
            String origin = ServletUriComponentsBuilder.fromRequestUri(request)
                    .replacePath(null).replaceQuery(null).build().toUriString();
            return SANE_ORIGIN.matcher(origin).matches() ? Optional.of(origin) : Optional.empty();
        } catch (IllegalArgumentException e) {
            return Optional.empty();
        }
    }
}
