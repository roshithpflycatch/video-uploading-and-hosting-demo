package com.example.videoapi.domain;

/** INITIATED -> UPLOADING -> UPLOADED -> PROCESSING -> READY | FAILED | ABANDONED */
public enum VideoStatus {
    INITIATED, UPLOADING, UPLOADED, PROCESSING, READY, FAILED, ABANDONED;

    /** True while the browser may still send parts. */
    public boolean isUploadOpen() {
        return this == INITIATED || this == UPLOADING;
    }

    /** True once the multipart upload has been completed on the S3 side. */
    public boolean isUploadFinished() {
        return this == UPLOADED || this == PROCESSING || this == READY || this == FAILED;
    }

    public boolean isTerminal() {
        return this == READY || this == FAILED || this == ABANDONED;
    }
}
