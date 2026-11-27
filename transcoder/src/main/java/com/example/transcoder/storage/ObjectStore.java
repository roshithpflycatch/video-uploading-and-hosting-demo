package com.example.transcoder.storage;

import java.nio.file.Path;

/** Port for the object store (S3 API). The worker only needs download, upload and prefix delete. */
public interface ObjectStore {

    void download(String bucket, String key, Path target);

    void upload(String bucket, String key, Path file, String contentType);

    int deletePrefix(String bucket, String prefix);
}
