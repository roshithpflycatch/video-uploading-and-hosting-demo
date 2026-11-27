package com.example.videoapi.controller;

import com.example.videoapi.dto.NetworkInfo;
import com.example.videoapi.service.NetworkInfoService;
import com.example.videoapi.storage.PublicOriginProvider;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

/** Public (no login): the login page shows it too, so people can find the app from their phone. */
@RestController
@RequestMapping("/api/info")
public class InfoController {

    private final NetworkInfoService network;
    private final PublicOriginProvider origins;

    public InfoController(NetworkInfoService network, PublicOriginProvider origins) {
        this.network = network;
        this.origins = origins;
    }

    @GetMapping
    public NetworkInfo info() {
        return network.describe(origins.currentOrigin().orElse("http://localhost"));
    }
}
