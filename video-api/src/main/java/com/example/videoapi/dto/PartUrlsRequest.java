package com.example.videoapi.dto;

import jakarta.validation.constraints.Min;
import jakarta.validation.constraints.NotEmpty;
import jakarta.validation.constraints.NotNull;
import java.util.List;

public record PartUrlsRequest(@NotEmpty List<@NotNull @Min(1) Integer> partNumbers) {}
