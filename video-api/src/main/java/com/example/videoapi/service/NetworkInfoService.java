package com.example.videoapi.service;

import com.example.videoapi.config.AppProperties;
import com.example.videoapi.dto.NetworkInfo;
import java.io.IOException;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;
import java.util.regex.Pattern;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Service;

/**
 * Tells the UI where other devices (a phone on the same Wi-Fi...) can reach the app.
 *
 * <p>The API runs inside a container, so it cannot see the host's LAN addresses itself. They come from either
 * {@code HOST_IPS} (explicit) or a file written at start-up by the {@code host-info} sidecar, which runs on the
 * host network.
 */
@Service
public class NetworkInfoService {

    private static final Logger log = LoggerFactory.getLogger(NetworkInfoService.class);
    private static final Pattern IPV4 = Pattern.compile("^(\\d{1,3})\\.(\\d{1,3})\\.(\\d{1,3})\\.(\\d{1,3})$");
    private static final Pattern IPV6 = Pattern.compile("^[0-9A-Fa-f:]{2,39}$");

    private final AppProperties.Network config;

    public NetworkInfoService(AppProperties props) {
        this.config = props.network();
    }

    public NetworkInfo describe(String currentOrigin) {
        String source = "env";
        List<String> ips = parse(Arrays.asList(blankToEmpty(config.hostIps()).split("[,\\s]+")));
        if (ips.isEmpty()) {
            source = "detected";
            ips = parse(readFile());
        }
        if (ips.isEmpty()) {
            source = "none";
        }
        return new NetworkInfo(currentOrigin, urlsFor(currentOrigin, ips), source);
    }

    /** Same scheme and port the caller used, one URL per usable address. */
    static List<String> urlsFor(String currentOrigin, List<String> ips) {
        String scheme = "http";
        String port = "";
        try {
            URI uri = URI.create(currentOrigin);
            if (uri.getScheme() != null) scheme = uri.getScheme();
            if (uri.getPort() > 0) port = ":" + uri.getPort();
        } catch (RuntimeException ignored) {
            // fall back to http without a port
        }
        List<String> urls = new ArrayList<>();
        for (String ip : ips) {
            String host = ip.contains(":") ? "[" + ip + "]" : ip;
            urls.add(scheme + "://" + host + port);
        }
        return urls;
    }

    /** Keeps only addresses another device could actually use: valid, not loopback, not link-local. */
    static List<String> parse(List<String> candidates) {
        Set<String> out = new LinkedHashSet<>();
        for (String raw : candidates) {
            String ip = raw == null ? "" : raw.trim();
            if (ip.isEmpty() || ip.startsWith("#")) continue;
            var v4 = IPV4.matcher(ip);
            if (v4.matches()) {
                int[] o = new int[4];
                boolean valid = true;
                for (int i = 0; i < 4; i++) {
                    o[i] = Integer.parseInt(v4.group(i + 1));
                    valid &= o[i] <= 255;
                }
                if (valid && o[0] != 127 && o[0] != 0 && !(o[0] == 169 && o[1] == 254)) out.add(ip);
            } else if (IPV6.matcher(ip).matches() && ip.contains(":")) {
                String lower = ip.toLowerCase();
                if (!lower.equals("::1") && !lower.startsWith("fe80")) out.add(ip);
            }
        }
        return List.copyOf(out);
    }

    private List<String> readFile() {
        String file = blankToEmpty(config.hostIpsFile());
        if (file.isEmpty()) return List.of();
        try {
            Path path = Path.of(file);
            return Files.exists(path) ? Files.readAllLines(path, StandardCharsets.UTF_8) : List.of();
        } catch (IOException | RuntimeException e) {
            log.debug("Could not read {}: {}", file, e.toString());
            return List.of();
        }
    }

    private static String blankToEmpty(String s) {
        return s == null ? "" : s.trim();
    }
}
