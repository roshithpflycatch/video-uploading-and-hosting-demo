package com.example.transcoder.ffmpeg;

public class FfmpegException extends RuntimeException {
    private final int exitCode;

    public FfmpegException(String message, int exitCode) {
        super(message);
        this.exitCode = exitCode;
    }

    public int exitCode() { return exitCode; }
}
