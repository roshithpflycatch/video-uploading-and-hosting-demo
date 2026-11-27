package com.example.videoapi.dto;

public record UploadedPartDto(int partNumber, String eTag, long size) {}
