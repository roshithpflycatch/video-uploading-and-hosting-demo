package com.example.videoapi.storage;

import com.example.videoapi.config.AppProperties;
import jakarta.annotation.PreDestroy;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.stereotype.Component;
import software.amazon.awssdk.core.exception.SdkException;
import software.amazon.awssdk.services.s3.S3Client;
import software.amazon.awssdk.services.s3.model.AbortMultipartUploadRequest;
import software.amazon.awssdk.services.s3.model.CompleteMultipartUploadRequest;
import software.amazon.awssdk.services.s3.model.CompletedMultipartUpload;
import software.amazon.awssdk.services.s3.model.CompletedPart;
import software.amazon.awssdk.services.s3.model.CreateMultipartUploadRequest;
import software.amazon.awssdk.services.s3.model.Delete;
import software.amazon.awssdk.services.s3.model.DeleteObjectRequest;
import software.amazon.awssdk.services.s3.model.DeleteObjectsRequest;
import software.amazon.awssdk.services.s3.model.HeadObjectRequest;
import software.amazon.awssdk.services.s3.model.HeadObjectResponse;
import software.amazon.awssdk.services.s3.model.ListObjectsV2Request;
import software.amazon.awssdk.services.s3.model.ListPartsRequest;
import software.amazon.awssdk.services.s3.model.ListPartsResponse;
import software.amazon.awssdk.services.s3.model.NoSuchUploadException;
import software.amazon.awssdk.services.s3.model.ObjectIdentifier;
import software.amazon.awssdk.services.s3.model.S3Exception;
import software.amazon.awssdk.services.s3.model.UploadPartRequest;
import software.amazon.awssdk.services.s3.presigner.S3Presigner;
import software.amazon.awssdk.services.s3.presigner.model.PresignedUploadPartRequest;
import software.amazon.awssdk.services.s3.presigner.model.UploadPartPresignRequest;

/** S3-API adapter (AWS SDK v2). Works against AWS S3, MinIO, SeaweedFS, Ceph RGW... */
@Component
@ConditionalOnProperty(name = "app.storage.type", havingValue = "s3", matchIfMissing = true)
public class S3VideoStorage implements VideoStorage {

    private static final Logger log = LoggerFactory.getLogger(S3VideoStorage.class);

    private static final int MAX_CACHED_PRESIGNERS = 32;

    private final S3Client s3;
    private final PresignerFactory presigners;
    private final PublicOriginProvider origins;
    private final String publicEndpoint;
    private final boolean autoEndpoint;
    private final String publicPathPrefix;
    private final S3Presigner fixedPresigner;
    /** auto mode only: one presigner per browser-facing origin (small LRU). */
    private final Map<String, S3Presigner> presignerByOrigin = Collections.synchronizedMap(
            new LinkedHashMap<>(16, 0.75f, true) {
                @Override
                protected boolean removeEldestEntry(Map.Entry<String, S3Presigner> eldest) {
                    return size() > MAX_CACHED_PRESIGNERS; // evicted presigners are simply garbage-collected
                }
            });

    public S3VideoStorage(S3Client s3, PresignerFactory presigners, PublicOriginProvider origins, AppProperties props) {
        this.s3 = s3;
        this.presigners = presigners;
        this.origins = origins;
        AppProperties.S3 cfg = props.storage().s3();
        String endpoint = trimTrailingSlash(blankToEmpty(cfg.publicEndpoint()));
        this.autoEndpoint = endpoint.equalsIgnoreCase("auto");
        this.publicEndpoint = autoEndpoint ? "" : endpoint;
        this.publicPathPrefix = normalizePrefix(blankToEmpty(cfg.publicPathPrefix()));
        this.fixedPresigner = autoEndpoint ? null : presigners.create(publicEndpoint.isEmpty() ? null : publicEndpoint);
    }

    @PreDestroy
    void close() {
        if (fixedPresigner != null) fixedPresigner.close();
        synchronized (presignerByOrigin) {
            presignerByOrigin.values().forEach(S3Presigner::close);
            presignerByOrigin.clear();
        }
    }

    @Override
    public String createMultipartUpload(String bucket, String key, String contentType) {
        try {
            CreateMultipartUploadRequest.Builder b = CreateMultipartUploadRequest.builder().bucket(bucket).key(key);
            if (contentType != null && !contentType.isBlank()) {
                b.contentType(contentType);
            }
            return s3.createMultipartUpload(b.build()).uploadId();
        } catch (SdkException e) {
            throw new StorageException("CreateMultipartUpload failed for " + bucket + "/" + key, e);
        }
    }

    @Override
    public PresignedPart presignUploadPart(String bucket, String key, String uploadId, int partNumber, Duration ttl) {
        try {
            UploadPartRequest request = UploadPartRequest.builder()
                    .bucket(bucket).key(key).uploadId(uploadId).partNumber(partNumber).build();
            String origin = publicEndpoint;
            S3Presigner presigner = fixedPresigner;
            if (autoEndpoint) {
                origin = origins.currentOrigin().orElseThrow(() -> new StorageException(
                        "Cannot determine the browser-facing address of this request; set PUBLIC_BASE_URL explicitly"));
                presigner = presignerByOrigin.computeIfAbsent(origin, o -> presigners.create(o));
            }
            PresignedUploadPartRequest presigned = presigner.presignUploadPart(UploadPartPresignRequest.builder()
                    .signatureDuration(ttl)
                    .uploadPartRequest(request)
                    .build());
            return new PresignedPart(partNumber, withPublicPrefix(presigned.url().toExternalForm(), origin));
        } catch (SdkException e) {
            throw new StorageException("Presign failed for part " + partNumber, e);
        }
    }

    /**
     * nginx publishes the S3 API under a path prefix (e.g. /storage) and strips it again before
     * proxying. SigV4 signs the path that the S3 server RECEIVES, so the prefix must be inserted
     * only after signing; otherwise the signature would cover a path nginx never forwards.
     */
    String withPublicPrefix(String signedUrl, String origin) {
        if (publicPathPrefix.isEmpty() || origin.isEmpty() || !signedUrl.startsWith(origin)) {
            return signedUrl;
        }
        return origin + publicPathPrefix + signedUrl.substring(origin.length());
    }

    @Override
    public List<StoredPart> listParts(String bucket, String key, String uploadId) {
        List<StoredPart> parts = new ArrayList<>();
        Integer marker = null;
        try {
            do {
                ListPartsResponse page = s3.listParts(ListPartsRequest.builder()
                        .bucket(bucket).key(key).uploadId(uploadId)
                        .maxParts(1000).partNumberMarker(marker).build());
                page.parts().forEach(p -> parts.add(new StoredPart(p.partNumber(), p.eTag(), p.size() == null ? 0 : p.size())));
                marker = Boolean.TRUE.equals(page.isTruncated()) ? page.nextPartNumberMarker() : null;
            } while (marker != null);
            return parts;
        } catch (NoSuchUploadException e) {
            throw new UploadNotFoundException(uploadId, e);
        } catch (S3Exception e) {
            if (e.statusCode() == 404) {
                throw new UploadNotFoundException(uploadId, e);
            }
            throw new StorageException("ListParts failed for " + bucket + "/" + key, e);
        } catch (SdkException e) {
            throw new StorageException("ListParts failed for " + bucket + "/" + key, e);
        }
    }

    @Override
    public void completeMultipartUpload(String bucket, String key, String uploadId, List<StoredPart> parts) {
        try {
            List<CompletedPart> completed = parts.stream()
                    .map(p -> CompletedPart.builder().partNumber(p.partNumber()).eTag(p.eTag()).build())
                    .toList();
            s3.completeMultipartUpload(CompleteMultipartUploadRequest.builder()
                    .bucket(bucket).key(key).uploadId(uploadId)
                    .multipartUpload(CompletedMultipartUpload.builder().parts(completed).build())
                    .build());
        } catch (NoSuchUploadException e) {
            throw new UploadNotFoundException(uploadId, e);
        } catch (SdkException e) {
            throw new StorageException("CompleteMultipartUpload failed for " + bucket + "/" + key, e);
        }
    }

    @Override
    public void abortMultipartUpload(String bucket, String key, String uploadId) {
        try {
            s3.abortMultipartUpload(AbortMultipartUploadRequest.builder()
                    .bucket(bucket).key(key).uploadId(uploadId).build());
        } catch (NoSuchUploadException e) {
            log.debug("Abort of unknown upload {} ignored", uploadId);
        } catch (S3Exception e) {
            if (e.statusCode() != 404) {
                throw new StorageException("AbortMultipartUpload failed for " + bucket + "/" + key, e);
            }
        } catch (SdkException e) {
            throw new StorageException("AbortMultipartUpload failed for " + bucket + "/" + key, e);
        }
    }

    @Override
    public Optional<StoredObject> head(String bucket, String key) {
        try {
            HeadObjectResponse r = s3.headObject(HeadObjectRequest.builder().bucket(bucket).key(key).build());
            return Optional.of(new StoredObject(r.contentLength() == null ? 0 : r.contentLength(), r.eTag()));
        } catch (S3Exception e) {
            if (e.statusCode() == 404) {
                return Optional.empty();
            }
            throw new StorageException("HeadObject failed for " + bucket + "/" + key, e);
        } catch (SdkException e) {
            throw new StorageException("HeadObject failed for " + bucket + "/" + key, e);
        }
    }

    @Override
    public void deleteObject(String bucket, String key) {
        try {
            s3.deleteObject(DeleteObjectRequest.builder().bucket(bucket).key(key).build());
        } catch (SdkException e) {
            throw new StorageException("DeleteObject failed for " + bucket + "/" + key, e);
        }
    }

    @Override
    public int deletePrefix(String bucket, String prefix) {
        int deleted = 0;
        try {
            for (var page : s3.listObjectsV2Paginator(ListObjectsV2Request.builder().bucket(bucket).prefix(prefix).build())) {
                List<ObjectIdentifier> ids = page.contents().stream()
                        .map(o -> ObjectIdentifier.builder().key(o.key()).build())
                        .toList();
                if (ids.isEmpty()) {
                    continue;
                }
                s3.deleteObjects(DeleteObjectsRequest.builder()
                        .bucket(bucket)
                        .delete(Delete.builder().objects(ids).quiet(true).build())
                        .build());
                deleted += ids.size();
            }
            return deleted;
        } catch (SdkException e) {
            throw new StorageException("DeletePrefix failed for " + bucket + "/" + prefix, e);
        }
    }

    private static String blankToEmpty(String s) {
        return s == null ? "" : s.trim();
    }

    private static String trimTrailingSlash(String s) {
        return s.endsWith("/") ? s.substring(0, s.length() - 1) : s;
    }

    private static String normalizePrefix(String p) {
        if (p.isEmpty()) return "";
        String s = p.startsWith("/") ? p : "/" + p;
        return trimTrailingSlash(s);
    }
}
