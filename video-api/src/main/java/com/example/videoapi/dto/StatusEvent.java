package com.example.videoapi.dto;

import com.example.videoapi.domain.VideoStatus;
import java.util.UUID;

/** Payload of the SSE "status" event. */
public record StatusEvent(UUID videoId, VideoStatus status, int progress, String error) {}
