package com.example.videoapi.dto;

import jakarta.validation.Valid;
import jakarta.validation.constraints.Min;
import jakarta.validation.constraints.NotBlank;
import java.util.List;

/** {@code parts} is optional: when omitted the server uses the ETags reported by ListParts. */
public record CompleteUploadRequest(List<@Valid CompletedPartDto> parts) {
    public record CompletedPartDto(@Min(1) int partNumber, @NotBlank String eTag) {}
}
