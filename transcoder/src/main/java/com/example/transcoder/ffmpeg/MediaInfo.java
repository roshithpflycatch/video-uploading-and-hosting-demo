package com.example.transcoder.ffmpeg;

/** What ffprobe tells us about the source (display orientation already applied). */
public record MediaInfo(double durationSec, int width, int height, double fps, boolean hasAudio) {

    /** The shorter side: how "p" resolutions are named, regardless of orientation. */
    public int shortSide() {
        return Math.min(width, height);
    }
}
