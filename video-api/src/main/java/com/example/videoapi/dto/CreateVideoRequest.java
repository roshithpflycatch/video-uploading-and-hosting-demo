package com.example.videoapi.dto;

import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.Positive;
import jakarta.validation.constraints.Size;

public record CreateVideoRequest(
        @NotBlank @Size(max = 255) String title,
        @NotBlank @Size(max = 255) String filename,
        @NotNull @Positive Long sizeBytes,
        @Size(max = 127) String contentType,
        @NotBlank @Size(max = 512) String fingerprint) {}
