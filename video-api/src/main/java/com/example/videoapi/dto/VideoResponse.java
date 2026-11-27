package com.example.videoapi.dto;

import com.example.videoapi.domain.VideoStatus;
import java.time.Instant;
import java.util.List;
import java.util.UUID;

public record VideoResponse(UUID id, String title, String owner, VideoStatus status, int progress, long sizeBytes,
                            Double durationSec, Integer width, Integer height, String originalFilename,
                            String thumbnailUrl, List<RenditionDto> renditions, String error, Instant createdAt,
                            Instant updatedAt, Instant readyAt) {}
