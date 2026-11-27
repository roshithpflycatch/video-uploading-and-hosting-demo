package com.example.videoapi.storage;

import java.time.Duration;
import java.util.List;
import java.util.Optional;

/**
 * Port for object storage. The control plane only ever needs multipart orchestration and
 * housekeeping calls - video bytes never flow through an implementation of this interface.
 * The only adapter today speaks the S3 API ({@link S3VideoStorage}), so AWS S3, MinIO,
 * SeaweedFS or Ceph can be swapped in through configuration alone.
 */
public interface VideoStorage {

    /** @return the multipart upload id */
    String createMultipartUpload(String bucket, String key, String contentType);

    /** Returns a URL the BROWSER can PUT one part to. */
    PresignedPart presignUploadPart(String bucket, String key, String uploadId, int partNumber, Duration ttl);

    /** @throws UploadNotFoundException if the multipart upload does not exist (any more) */
    List<StoredPart> listParts(String bucket, String key, String uploadId);

    void completeMultipartUpload(String bucket, String key, String uploadId, List<StoredPart> parts);

    /** Idempotent: aborting an unknown upload is not an error. */
    void abortMultipartUpload(String bucket, String key, String uploadId);

    Optional<StoredObject> head(String bucket, String key);

    void deleteObject(String bucket, String key);

    /** @return number of objects deleted */
    int deletePrefix(String bucket, String prefix);

    record StoredPart(int partNumber, String eTag, long size) {}

    record StoredObject(long size, String eTag) {}

    record PresignedPart(int partNumber, String url) {}
}
