package com.example.videoapi.exception;

import java.time.Instant;
import java.util.Map;

/** The single JSON error shape returned by every failing endpoint. */
public record ApiError(Instant timestamp, int status, String error, String code, String message, String path,
                       Map<String, Object> details) {}
