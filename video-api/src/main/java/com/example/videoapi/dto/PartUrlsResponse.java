package com.example.videoapi.dto;

import java.time.Instant;
import java.util.List;

public record PartUrlsResponse(List<PartUrl> parts, Instant expiresAt) {}
