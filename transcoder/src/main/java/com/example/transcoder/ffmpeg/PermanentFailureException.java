package com.example.transcoder.ffmpeg;

/** A failure that retrying cannot fix (corrupt upload, not a video, ...): the job fails immediately. */
public class PermanentFailureException extends RuntimeException {
    public PermanentFailureException(String message) {
        super(message);
    }
}
