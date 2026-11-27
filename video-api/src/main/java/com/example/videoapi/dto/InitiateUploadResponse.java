package com.example.videoapi.dto;

import com.example.videoapi.domain.VideoStatus;
import java.time.Instant;
import java.util.List;
import java.util.UUID;

public record InitiateUploadResponse(UUID videoId, String uploadId, int partSize, int partCount, VideoStatus status,
                                     List<PartUrl> parts, Instant urlsExpireAt) {}
