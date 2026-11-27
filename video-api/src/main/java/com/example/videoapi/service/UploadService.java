package com.example.videoapi.service;

import com.example.videoapi.config.AppProperties;
import com.example.videoapi.domain.Video;
import com.example.videoapi.domain.VideoStatus;
import com.example.videoapi.dto.CompleteUploadRequest;
import com.example.videoapi.dto.CreateVideoRequest;
import com.example.videoapi.dto.InitiateUploadResponse;
import com.example.videoapi.dto.PartUrl;
import com.example.videoapi.dto.PartUrlsResponse;
import com.example.videoapi.dto.ResumeResponse;
import com.example.videoapi.dto.UploadedPartDto;
import com.example.videoapi.dto.VideoResponse;
import com.example.videoapi.exception.ApiException;
import com.example.videoapi.queue.JobPublisher;
import com.example.videoapi.repository.VideoRepository;
import com.example.videoapi.security.AuthenticatedUser;
import com.example.videoapi.storage.UploadNotFoundException;
import com.example.videoapi.storage.VideoStorage;
import com.example.videoapi.storage.VideoStorage.StoredPart;
import java.time.Clock;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Collection;
import java.util.HashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import java.util.regex.Pattern;
import java.util.stream.IntStream;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Service;
import org.springframework.transaction.support.TransactionTemplate;

/**
 * Orchestrates S3 multipart uploads. It hands out presigned URLs and reconciles state; it never
 * sees a single byte of video.
 */
@Service
public class UploadService {

    private static final Logger log = LoggerFactory.getLogger(UploadService.class);
    /** S3 hard limit. */
    static final int MAX_PARTS = 10_000;
    private static final Pattern SAFE_EXTENSION = Pattern.compile("\\.[a-z0-9]{1,8}");

    private final VideoRepository videos;
    private final VideoStorage storage;
    private final JobPublisher jobPublisher;
    private final VideoAccess access;
    private final VideoMapper mapper;
    private final AppProperties props;
    private final TransactionTemplate tx;
    private final Clock clock;

    public UploadService(VideoRepository videos, VideoStorage storage, JobPublisher jobPublisher, VideoAccess access,
                         VideoMapper mapper, AppProperties props, TransactionTemplate tx, Clock clock) {
        this.videos = videos;
        this.storage = storage;
        this.jobPublisher = jobPublisher;
        this.access = access;
        this.mapper = mapper;
        this.props = props;
        this.tx = tx;
        this.clock = clock;
    }

    // ---------------------------------------------------------------------------------------
    // POST /api/videos
    // ---------------------------------------------------------------------------------------
    public InitiateUploadResponse initiate(AuthenticatedUser user, CreateVideoRequest req) {
        int partSize = props.upload().partSize();
        long size = req.sizeBytes();
        if (size > props.upload().maxFileSize()) {
            throw ApiException.badRequest("FILE_TOO_LARGE",
                    "File exceeds the maximum size of " + props.upload().maxFileSize() + " bytes");
        }
        long partCount = (size + partSize - 1) / partSize;
        if (partCount > MAX_PARTS) {
            throw ApiException.badRequest("FILE_TOO_LARGE",
                    "File would need " + partCount + " parts; S3 allows at most " + MAX_PARTS);
        }
        String contentType = req.contentType();
        if (contentType != null && !contentType.isBlank()
                && !contentType.toLowerCase(Locale.ROOT).startsWith("video/")
                && !contentType.equalsIgnoreCase("application/octet-stream")) {
            throw ApiException.badRequest("UNSUPPORTED_FILE_TYPE", "Only video files can be uploaded");
        }

        UUID id = UUID.randomUUID();
        String rawKey = id + "/source" + safeExtension(req.filename());
        String bucket = props.storage().s3().rawBucket();
        String uploadId = storage.createMultipartUpload(bucket, rawKey, contentType);

        Video video = new Video(id, user.username(), req.title().trim());
        video.setOriginalFilename(req.filename());
        video.setContentType(contentType);
        video.setStatus(VideoStatus.INITIATED);
        video.setRawKey(rawKey);
        video.setSizeBytes(size);
        video.setFileFingerprint(req.fingerprint());
        video.setUploadId(uploadId);
        video.setPartSize(partSize);
        try {
            videos.save(video);
        } catch (RuntimeException e) {
            safeAbort(bucket, rawKey, uploadId);
            throw e;
        }

        int first = Math.min((int) partCount, props.upload().initialPartUrls());
        List<PartUrl> urls = presign(video, IntStream.rangeClosed(1, first).boxed().toList());
        log.info("Upload initiated video={} owner={} size={} parts={}", id, user.username(), size, partCount);
        return new InitiateUploadResponse(id, uploadId, partSize, (int) partCount, video.getStatus(), urls, urlExpiry());
    }

    // ---------------------------------------------------------------------------------------
    // POST /api/videos/{id}/parts/urls
    // ---------------------------------------------------------------------------------------
    public PartUrlsResponse partUrls(AuthenticatedUser user, UUID id, List<Integer> partNumbers) {
        Video video = access.require(user, id);
        requireUploadOpen(video);
        if (partNumbers.size() > props.upload().maxPartUrlsPerRequest()) {
            throw ApiException.badRequest("TOO_MANY_PARTS",
                    "At most " + props.upload().maxPartUrlsPerRequest() + " part URLs per request");
        }
        int count = video.partCount();
        for (int n : partNumbers) {
            if (n < 1 || n > count) {
                throw ApiException.badRequest("INVALID_PART_NUMBER", "Part " + n + " is outside 1.." + count);
            }
        }
        markActive(id);
        return new PartUrlsResponse(presign(video, partNumbers.stream().distinct().sorted().toList()), urlExpiry());
    }

    // ---------------------------------------------------------------------------------------
    // GET /api/videos/{id}/upload   (resume)
    // ---------------------------------------------------------------------------------------
    public ResumeResponse resume(AuthenticatedUser user, UUID id) {
        Video video = access.require(user, id);
        int count = video.partCount();
        if (!video.getStatus().isUploadOpen()) {
            // Finished, failed or abandoned: nothing to upload any more; the client follows the status.
            return new ResumeResponse(id, null, video.getStatus(), false, video.getPartSize(), count,
                    video.getSizeBytes(), List.of(), List.of(), List.of(), null);
        }

        List<StoredPart> serverParts;
        try {
            serverParts = storage.listParts(rawBucket(), video.getRawKey(), video.getUploadId());
        } catch (UploadNotFoundException e) {
            // The multipart upload vanished (e.g. S3-side lifecycle rule): resuming is impossible.
            throw ApiException.conflict("UPLOAD_NOT_FOUND",
                    "The upload no longer exists on the storage backend; start a new upload");
        }
        markActive(id);

        List<StoredPart> good = validParts(video, serverParts);
        List<Integer> missing = missingParts(video, good);
        List<Integer> urlParts = missing.stream().limit(props.upload().maxPartUrlsPerRequest()).toList();
        List<UploadedPartDto> uploaded = good.stream()
                .map(p -> new UploadedPartDto(p.partNumber(), p.eTag(), p.size())).toList();
        return new ResumeResponse(id, video.getUploadId(), VideoStatus.UPLOADING, true, video.getPartSize(), count,
                video.getSizeBytes(), uploaded, missing, presign(video, urlParts), urlExpiry());
    }

    // ---------------------------------------------------------------------------------------
    // POST /api/videos/{id}/upload/complete   (idempotent)
    // ---------------------------------------------------------------------------------------
    public VideoResponse complete(AuthenticatedUser user, UUID id, CompleteUploadRequest request) {
        // One transaction: lock the row, finish the S3 upload, mark UPLOADED and enqueue the job.
        // The row lock serialises concurrent/duplicate calls, so retries are safe.
        return tx.execute(status -> {
            Video video = access.requireForUpdate(user, id);
            if (video.getStatus().isUploadFinished()) {
                return mapper.toResponse(video); // already completed: idempotent success
            }
            if (video.getStatus() == VideoStatus.ABANDONED) {
                throw ApiException.conflict("UPLOAD_ABANDONED", "This upload was aborted or abandoned");
            }

            String bucket = rawBucket();
            Optional<VideoStorage.StoredObject> finalObject;
            try {
                List<StoredPart> serverParts = storage.listParts(bucket, video.getRawKey(), video.getUploadId());
                List<StoredPart> good = validParts(video, serverParts);
                List<Integer> missing = missingParts(video, good);
                if (!missing.isEmpty()) {
                    throw ApiException.conflict("UPLOAD_INCOMPLETE",
                            missing.size() + " part(s) are still missing", missing);
                }
                storage.completeMultipartUpload(bucket, video.getRawKey(), video.getUploadId(),
                        completionList(good, request));
                finalObject = storage.head(bucket, video.getRawKey());
            } catch (UploadNotFoundException e) {
                // Crash window: S3 completed the upload but we died before committing. The object exists.
                finalObject = storage.head(bucket, video.getRawKey());
                if (finalObject.isEmpty()) {
                    throw ApiException.conflict("UPLOAD_NOT_FOUND", "The upload no longer exists; start a new upload");
                }
                log.warn("Upload {} was already completed on the storage backend; finishing bookkeeping", id);
            }

            finalObject.ifPresent(o -> video.setSizeBytes(o.size()));
            video.setUploadId(null);
            video.setStatus(VideoStatus.UPLOADED);
            videos.save(video);
            jobPublisher.publish(video.getId()); // same transaction as the status change
            log.info("Upload completed video={} size={}", id, video.getSizeBytes());
            return mapper.toResponse(video);
        });
    }

    // ---------------------------------------------------------------------------------------
    // DELETE /api/videos/{id}/upload   (abort)
    // ---------------------------------------------------------------------------------------
    public void abort(AuthenticatedUser user, UUID id) {
        tx.executeWithoutResult(status -> {
            Video video = access.requireForUpdate(user, id);
            if (video.getStatus() == VideoStatus.ABANDONED) {
                return; // idempotent
            }
            if (!video.getStatus().isUploadOpen()) {
                throw ApiException.conflict("UPLOAD_ALREADY_COMPLETED",
                        "The upload is already complete; delete the video instead");
            }
            storage.abortMultipartUpload(rawBucket(), video.getRawKey(), video.getUploadId());
            video.setUploadId(null);
            video.setStatus(VideoStatus.ABANDONED);
            videos.save(video);
        });
    }

    // ---------------------------------------------------------------------------------------
    // helpers
    // ---------------------------------------------------------------------------------------
    private void requireUploadOpen(Video video) {
        if (!video.getStatus().isUploadOpen()) {
            throw ApiException.conflict("UPLOAD_NOT_OPEN", "Upload is " + video.getStatus() + "; no more parts accepted");
        }
    }

    /** Marks upload activity: INITIATED -> UPLOADING and refreshes updated_at for the abandon sweeper. */
    private void markActive(UUID id) {
        tx.executeWithoutResult(s -> videos.findByIdForUpdate(id).ifPresent(v -> {
            if (v.getStatus() == VideoStatus.INITIATED) {
                v.setStatus(VideoStatus.UPLOADING);
            }
            v.touch();
            videos.save(v);
        }));
    }

    private List<PartUrl> presign(Video video, Collection<Integer> partNumbers) {
        List<PartUrl> urls = new ArrayList<>(partNumbers.size());
        for (int n : partNumbers) {
            var p = storage.presignUploadPart(rawBucket(), video.getRawKey(), video.getUploadId(), n,
                    props.upload().presignTtl());
            urls.add(new PartUrl(n, p.url()));
        }
        return urls;
    }

    private Instant urlExpiry() {
        return clock.instant().plus(props.upload().presignTtl());
    }

    private String rawBucket() {
        return props.storage().s3().rawBucket();
    }

    private void safeAbort(String bucket, String key, String uploadId) {
        try {
            storage.abortMultipartUpload(bucket, key, uploadId);
        } catch (RuntimeException e) {
            log.warn("Could not abort orphaned multipart upload {}", uploadId, e);
        }
    }

    static long expectedPartSize(Video video, int partNumber) {
        int count = video.partCount();
        return partNumber < count ? video.getPartSize() : video.getSizeBytes() - (long) (count - 1) * video.getPartSize();
    }

    /** Parts that exist on the backend with the exact expected size (a truncated part counts as missing). */
    static List<StoredPart> validParts(Video video, List<StoredPart> serverParts) {
        int count = video.partCount();
        return serverParts.stream()
                .filter(p -> p.partNumber() >= 1 && p.partNumber() <= count)
                .filter(p -> p.size() == expectedPartSize(video, p.partNumber()))
                .sorted(java.util.Comparator.comparingInt(StoredPart::partNumber))
                .toList();
    }

    static List<Integer> missingParts(Video video, List<StoredPart> validParts) {
        var have = validParts.stream().map(StoredPart::partNumber).collect(java.util.stream.Collectors.toSet());
        return IntStream.rangeClosed(1, video.partCount()).filter(n -> !have.contains(n)).boxed().toList();
    }

    /** ETags from the browser win when supplied (S3 validates them); otherwise use ListParts' ETags. */
    static List<StoredPart> completionList(List<StoredPart> serverParts, CompleteUploadRequest request) {
        Map<Integer, String> fromClient = new HashMap<>();
        if (request != null && request.parts() != null) {
            request.parts().forEach(p -> fromClient.put(p.partNumber(), p.eTag()));
        }
        return serverParts.stream()
                .sorted(java.util.Comparator.comparingInt(StoredPart::partNumber))
                .map(p -> new StoredPart(p.partNumber(), fromClient.getOrDefault(p.partNumber(), p.eTag()), p.size()))
                .toList();
    }

    static String safeExtension(String filename) {
        int dot = filename.lastIndexOf('.');
        if (dot < 0) return ".bin";
        String ext = filename.substring(dot).toLowerCase(Locale.ROOT);
        return SAFE_EXTENSION.matcher(ext).matches() ? ext : ".bin";
    }
}
