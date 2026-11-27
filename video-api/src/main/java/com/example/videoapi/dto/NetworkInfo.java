package com.example.videoapi.dto;

import java.util.List;

/**
 * @param currentUrl  the address this very request used (what the browser has in its address bar)
 * @param networkUrls where OTHER devices on the same network can open the app (empty if unknown)
 * @param source      "env" (HOST_IPS), "detected" (host-info sidecar) or "none"
 */
public record NetworkInfo(String currentUrl, List<String> networkUrls, String source) {}
