package com.example.videoapi.dto;

import com.example.videoapi.domain.VideoStatus;
import java.time.Instant;
import java.util.List;
import java.util.UUID;

/**
 * Answer to GET /upload. {@code uploadActive=false} means the S3 upload is already finished (or
 * closed) and the client should just follow the processing status.
 */
public record ResumeResponse(UUID videoId, String uploadId, VideoStatus status, boolean uploadActive, int partSize,
                             int partCount, long sizeBytes, List<UploadedPartDto> uploadedParts,
                             List<Integer> missingParts, List<PartUrl> parts, Instant urlsExpireAt) {}
