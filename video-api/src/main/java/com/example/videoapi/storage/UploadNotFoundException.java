package com.example.videoapi.storage;

public class UploadNotFoundException extends StorageException {
    public UploadNotFoundException(String uploadId, Throwable cause) {
        super("Multipart upload not found: " + uploadId, cause);
    }
}
