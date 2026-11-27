package com.example.videoapi.dto;

import java.time.Instant;
import java.util.List;

public record PlaybackResponse(String url, Instant expiresAt, Double durationSec, List<RenditionDto> renditions) {}
