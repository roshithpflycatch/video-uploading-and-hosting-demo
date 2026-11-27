package com.example.transcoder.queue;

import java.util.List;

/** Everything recorded when a transcode finishes. */
public record JobResult(double durationSec, int width, int height, String hlsPath, List<RenditionRow> renditions) {
    public record RenditionRow(String name, String resolution, int bandwidth) {}
}
