package com.example.videoapi.service;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyCollection;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import com.example.videoapi.domain.Video;
import com.example.videoapi.domain.VideoStatus;
import com.example.videoapi.repository.VideoRepository;
import com.example.videoapi.storage.VideoStorage;
import com.example.videoapi.support.TestProps;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.List;
import java.util.Optional;
import java.util.UUID;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.Mockito;
import org.springframework.test.util.ReflectionTestUtils;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.SimpleTransactionStatus;
import org.springframework.transaction.support.TransactionTemplate;

class CleanupServiceTest {

    private static final Instant NOW = Instant.parse("2026-06-15T12:00:00Z");

    private final VideoRepository videos = mock(VideoRepository.class);
    private final VideoStorage storage = mock(VideoStorage.class);
    private CleanupService service;

    @BeforeEach
    void setUp() {
        PlatformTransactionManager tm = mock(PlatformTransactionManager.class);
        when(tm.getTransaction(any())).thenReturn(new SimpleTransactionStatus());
        service = new CleanupService(videos, storage, TestProps.create(), new TransactionTemplate(tm),
                Clock.fixed(NOW, ZoneOffset.UTC));
    }

    private Video video(VideoStatus status, Instant updatedAt) {
        Video v = new Video(UUID.randomUUID(), "alice", "t");
        v.setStatus(status);
        v.setRawKey(v.getId() + "/source.mp4");
        v.setUploadId("up-1");
        ReflectionTestUtils.setField(v, "updatedAt", updatedAt);
        return v;
    }

    @Test
    void uploadsUntouchedFor24HoursAreAbortedAndMarkedAbandoned() {
        Video stale = video(VideoStatus.UPLOADING, NOW.minus(Duration.ofHours(25)));
        when(videos.findTop100ByStatusInAndUpdatedAtBefore(anyCollection(), eq(NOW.minus(Duration.ofHours(24)))))
                .thenReturn(List.of(stale));
        when(videos.findByIdForUpdate(stale.getId())).thenReturn(Optional.of(stale));

        assertThat(service.abandonStaleUploads()).isEqualTo(1);

        verify(storage).abortMultipartUpload("raw", stale.getRawKey(), "up-1");
        assertThat(stale.getStatus()).isEqualTo(VideoStatus.ABANDONED);
        assertThat(stale.getUploadId()).isNull();
    }

    @Test
    void anUploadResumedWhileTheSweeperRunsIsLeftAlone() {
        Video resumed = video(VideoStatus.UPLOADING, NOW.minus(Duration.ofMinutes(1)));
        when(videos.findTop100ByStatusInAndUpdatedAtBefore(anyCollection(), any())).thenReturn(List.of(resumed));
        when(videos.findByIdForUpdate(resumed.getId())).thenReturn(Optional.of(resumed));

        assertThat(service.abandonStaleUploads()).isZero();

        verify(storage, never()).abortMultipartUpload(any(), any(), any());
        assertThat(resumed.getStatus()).isEqualTo(VideoStatus.UPLOADING);
    }

    @Test
    void onlyOpenUploadsAreCandidatesForAbandoning() {
        service.abandonStaleUploads();

        verify(videos).findTop100ByStatusInAndUpdatedAtBefore(
                eq(List.of(VideoStatus.INITIATED, VideoStatus.UPLOADING)), any());
    }

    @Test
    void rawFilesAreDeletedSevenDaysAfterReady() {
        Video ready = video(VideoStatus.READY, NOW);
        when(videos.findTop100ByStatusAndReadyAtBeforeAndRawDeletedAtIsNullAndRawKeyIsNotNull(
                VideoStatus.READY, NOW.minus(Duration.ofDays(7)))).thenReturn(List.of(ready));

        assertThat(service.deleteExpiredRawFiles()).isEqualTo(1);

        verify(storage).deleteObject("raw", ready.getRawKey());
        assertThat(ready.getRawDeletedAt()).isEqualTo(NOW);
    }

    @Test
    void rawFilesOfFailedVideosAreNeverDeleted() {
        service.deleteExpiredRawFiles();

        // the retention sweep asks the repository for READY videos only - FAILED is never queried,
        // so a failed video's raw upload stays available for debugging / re-processing
        verify(videos).findTop100ByStatusAndReadyAtBeforeAndRawDeletedAtIsNullAndRawKeyIsNotNull(
                eq(VideoStatus.READY), any());
        verify(videos, never()).findTop100ByStatusAndReadyAtBeforeAndRawDeletedAtIsNullAndRawKeyIsNotNull(
                eq(VideoStatus.FAILED), any());
        verify(storage, never()).deleteObject(any(), any());
    }

    @Test
    void aStorageErrorOnOneVideoDoesNotStopTheSweep() {
        Video bad = video(VideoStatus.READY, NOW);
        Video good = video(VideoStatus.READY, NOW);
        when(videos.findTop100ByStatusAndReadyAtBeforeAndRawDeletedAtIsNullAndRawKeyIsNotNull(any(), any()))
                .thenReturn(List.of(bad, good));
        Mockito.doThrow(new RuntimeException("s3 down")).when(storage).deleteObject("raw", bad.getRawKey());

        assertThat(service.deleteExpiredRawFiles()).isEqualTo(1);

        assertThat(bad.getRawDeletedAt()).isNull();   // will be retried on the next run
        assertThat(good.getRawDeletedAt()).isEqualTo(NOW);
    }
}
