package com.example.videoapi.service;

import com.example.videoapi.config.AppProperties;
import com.example.videoapi.domain.Video;
import com.example.videoapi.domain.VideoStatus;
import com.example.videoapi.repository.VideoRepository;
import com.example.videoapi.storage.VideoStorage;
import java.time.Clock;
import java.time.Instant;
import java.util.List;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Service;
import org.springframework.transaction.support.TransactionTemplate;

/**
 * Housekeeping:
 * <ul>
 *   <li>uploads untouched for {@code abandon-after} (24h) -> multipart aborted, status ABANDONED;</li>
 *   <li>raw files are deleted {@code raw-retention} (7d) after READY;</li>
 *   <li>raw files of FAILED videos are NEVER deleted (kept for debugging / re-processing).</li>
 * </ul>
 */
@Service
public class CleanupService {

    private static final Logger log = LoggerFactory.getLogger(CleanupService.class);

    private final VideoRepository videos;
    private final VideoStorage storage;
    private final AppProperties props;
    private final TransactionTemplate tx;
    private final Clock clock;

    public CleanupService(VideoRepository videos, VideoStorage storage, AppProperties props, TransactionTemplate tx,
                          Clock clock) {
        this.videos = videos;
        this.storage = storage;
        this.props = props;
        this.tx = tx;
        this.clock = clock;
    }

    @Scheduled(fixedDelayString = "${app.cleanup.interval}", initialDelayString = "PT30S")
    public void scheduledRun() {
        if (!props.cleanup().enabled()) {
            return;
        }
        try {
            abandonStaleUploads();
            deleteExpiredRawFiles();
        } catch (RuntimeException e) {
            log.error("Cleanup run failed", e);
        }
    }

    public int abandonStaleUploads() {
        Instant cutoff = clock.instant().minus(props.cleanup().abandonAfter());
        List<Video> stale = videos.findTop100ByStatusInAndUpdatedAtBefore(
                List.of(VideoStatus.INITIATED, VideoStatus.UPLOADING), cutoff);
        int abandoned = 0;
        for (Video candidate : stale) {
            try {
                Boolean done = tx.execute(s -> {
                    // Re-check under a row lock: the user may have resumed in the meantime.
                    Video v = videos.findByIdForUpdate(candidate.getId()).orElse(null);
                    if (v == null || !v.getStatus().isUploadOpen() || !v.getUpdatedAt().isBefore(cutoff)) {
                        return false;
                    }
                    if (v.getUploadId() != null) {
                        storage.abortMultipartUpload(props.storage().s3().rawBucket(), v.getRawKey(), v.getUploadId());
                    }
                    v.setUploadId(null);
                    v.setStatus(VideoStatus.ABANDONED);
                    videos.save(v);
                    return true;
                });
                if (Boolean.TRUE.equals(done)) {
                    abandoned++;
                    log.info("Abandoned stale upload video={}", candidate.getId());
                }
            } catch (RuntimeException e) {
                log.warn("Could not abandon upload {}: {}", candidate.getId(), e.toString());
            }
        }
        return abandoned;
    }

    public int deleteExpiredRawFiles() {
        Instant cutoff = clock.instant().minus(props.cleanup().rawRetention());
        // Only READY videos qualify. FAILED videos keep their raw upload.
        List<Video> due = videos.findTop100ByStatusAndReadyAtBeforeAndRawDeletedAtIsNullAndRawKeyIsNotNull(
                VideoStatus.READY, cutoff);
        int deleted = 0;
        for (Video v : due) {
            try {
                storage.deleteObject(props.storage().s3().rawBucket(), v.getRawKey());
                v.setRawDeletedAt(clock.instant());
                videos.save(v);
                deleted++;
                log.info("Deleted raw file of video={} (READY since {})", v.getId(), v.getReadyAt());
            } catch (RuntimeException e) {
                log.warn("Could not delete raw file of {}: {}", v.getId(), e.toString());
            }
        }
        return deleted;
    }
}
