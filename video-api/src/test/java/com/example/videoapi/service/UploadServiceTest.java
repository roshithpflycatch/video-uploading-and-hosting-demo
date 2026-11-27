package com.example.videoapi.service;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

import com.example.videoapi.config.AppProperties;
import com.example.videoapi.domain.Video;
import com.example.videoapi.domain.VideoStatus;
import com.example.videoapi.dto.CompleteUploadRequest;
import com.example.videoapi.dto.CreateVideoRequest;
import com.example.videoapi.dto.VideoResponse;
import com.example.videoapi.exception.ApiException;
import com.example.videoapi.queue.JobPublisher;
import com.example.videoapi.repository.VideoRepository;
import com.example.videoapi.security.AuthenticatedUser;
import com.example.videoapi.storage.UploadNotFoundException;
import com.example.videoapi.storage.VideoStorage;
import com.example.videoapi.storage.VideoStorage.PresignedPart;
import com.example.videoapi.storage.VideoStorage.StoredObject;
import com.example.videoapi.storage.VideoStorage.StoredPart;
import com.example.videoapi.support.TestProps;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.List;
import java.util.Optional;
import java.util.UUID;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.mockito.ArgumentCaptor;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.SimpleTransactionStatus;
import org.springframework.transaction.support.TransactionTemplate;

@ExtendWith(MockitoExtension.class)
class UploadServiceTest {

    private static final int MIB = 1024 * 1024;
    private static final AuthenticatedUser ALICE = new AuthenticatedUser("alice", false);
    private static final AuthenticatedUser BOB = new AuthenticatedUser("bob", false);
    private static final AuthenticatedUser ADMIN = new AuthenticatedUser("admin", true);

    @Mock VideoRepository videos;
    @Mock VideoStorage storage;
    @Mock JobPublisher jobs;
    @Mock VideoMapper mapper;
    @Mock PlatformTransactionManager txManager;

    private UploadService service;

    @BeforeEach
    void setUp() {
        org.mockito.Mockito.lenient().when(txManager.getTransaction(any())).thenReturn(new SimpleTransactionStatus());
        org.mockito.Mockito.lenient().when(videos.save(any(Video.class))).thenAnswer(i -> i.getArgument(0));
        org.mockito.Mockito.lenient().when(storage.presignUploadPart(anyString(), anyString(), anyString(), anyInt(), any()))
                .thenAnswer(i -> new PresignedPart(i.getArgument(3), "http://browser/part/" + i.getArgument(3)));
        service = newService(TestProps.create());
    }

    private UploadService newService(AppProperties props) {
        return new UploadService(videos, storage, jobs, new VideoAccess(videos), mapper, props,
                new TransactionTemplate(txManager), Clock.fixed(Instant.parse("2026-01-01T00:00:00Z"), ZoneOffset.UTC));
    }

    private Video openVideo(long size) {
        Video v = new Video(UUID.randomUUID(), "alice", "clip");
        v.setStatus(VideoStatus.UPLOADING);
        v.setSizeBytes(size);
        v.setPartSize(10 * MIB);
        v.setRawKey(v.getId() + "/source.mp4");
        v.setUploadId("upload-1");
        org.mockito.Mockito.lenient().when(videos.findById(v.getId())).thenReturn(Optional.of(v));
        org.mockito.Mockito.lenient().when(videos.findByIdForUpdate(v.getId())).thenReturn(Optional.of(v));
        return v;
    }

    private static StoredPart part(int n, long size) {
        return new StoredPart(n, "\"etag-" + n + "\"", size);
    }

    // ---------------------------------------------------------------- initiate
    @Test
    void initiateOpensMultipartUploadAndPresignsTheFirstBatchOfParts() {
        when(storage.createMultipartUpload(eq("raw"), anyString(), eq("video/mp4"))).thenReturn("upload-1");

        var res = service.initiate(ALICE, new CreateVideoRequest("  My clip ", "clip.MP4", 25L * MIB, "video/mp4", "fp"));

        assertThat(res.partSize()).isEqualTo(10 * MIB);
        assertThat(res.partCount()).isEqualTo(3); // 10 + 10 + 5 MiB
        assertThat(res.parts()).extracting("partNumber").containsExactly(1, 2, 3);
        assertThat(res.uploadId()).isEqualTo("upload-1");
        assertThat(res.urlsExpireAt()).isEqualTo(Instant.parse("2026-01-01T00:15:00Z")); // 15 min

        ArgumentCaptor<Video> saved = ArgumentCaptor.forClass(Video.class);
        verify(videos).save(saved.capture());
        Video v = saved.getValue();
        assertThat(v.getStatus()).isEqualTo(VideoStatus.INITIATED);
        assertThat(v.getOwner()).isEqualTo("alice");
        assertThat(v.getTitle()).isEqualTo("My clip");
        assertThat(v.getRawKey()).isEqualTo(v.getId() + "/source.mp4");
        assertThat(v.getUploadId()).isEqualTo("upload-1");
        assertThat(v.getFileFingerprint()).isEqualTo("fp");
    }

    @Test
    void initiateOnlyPresignsTheConfiguredFirstBatchForBigFiles() {
        when(storage.createMultipartUpload(any(), any(), any())).thenReturn("u");

        var res = service.initiate(ALICE, new CreateVideoRequest("big", "big.mp4", 1_000L * MIB, "video/mp4", "fp"));

        assertThat(res.partCount()).isEqualTo(100);
        assertThat(res.parts()).hasSize(20); // initial-part-urls; the client asks for more via /parts/urls
    }

    @Test
    void initiateRejectsFilesNeedingMoreThanTenThousandParts() {
        UploadService unlimited = newService(TestProps.create(Long.MAX_VALUE));
        long tooBig = 10_001L * 10 * MIB;

        assertThatThrownBy(() -> unlimited.initiate(ALICE, new CreateVideoRequest("t", "f.mp4", tooBig, "video/mp4", "fp")))
                .isInstanceOfSatisfying(ApiException.class, e -> assertThat(e.code()).isEqualTo("FILE_TOO_LARGE"));
        verifyNoInteractions(storage);
    }

    @Test
    void initiateRejectsFilesAboveTheConfiguredMaximum() {
        assertThatThrownBy(() -> service.initiate(ALICE,
                new CreateVideoRequest("t", "f.mp4", 51L * 1024 * 1024 * 1024, "video/mp4", "fp")))
                .isInstanceOfSatisfying(ApiException.class, e -> assertThat(e.code()).isEqualTo("FILE_TOO_LARGE"));
    }

    @Test
    void initiateRejectsNonVideoContent() {
        assertThatThrownBy(() -> service.initiate(ALICE,
                new CreateVideoRequest("t", "f.pdf", 5L * MIB, "application/pdf", "fp")))
                .isInstanceOfSatisfying(ApiException.class, e -> assertThat(e.code()).isEqualTo("UNSUPPORTED_FILE_TYPE"));
        verifyNoInteractions(storage);
    }

    @Test
    void initiateAbortsTheS3UploadIfTheRowCannotBeSaved() {
        when(storage.createMultipartUpload(any(), any(), any())).thenReturn("orphan");
        when(videos.save(any(Video.class))).thenThrow(new IllegalStateException("db down"));

        assertThatThrownBy(() -> service.initiate(ALICE, new CreateVideoRequest("t", "f.mp4", 5L * MIB, "video/mp4", "fp")))
                .isInstanceOf(IllegalStateException.class);
        verify(storage).abortMultipartUpload(eq("raw"), anyString(), eq("orphan"));
    }

    @ParameterizedTest
    @CsvSource({"movie.MP4,.mp4", "a.b.mkv,.mkv", "noextension,.bin", "weird.ex!t,.bin", "evil.../../x,.bin"})
    void rawKeyExtensionIsSanitised(String filename, String expected) {
        assertThat(UploadService.safeExtension(filename)).isEqualTo(expected);
    }

    // ---------------------------------------------------------------- part urls
    @Test
    void partUrlsAreRefusedForPartsOutsideTheFile() {
        Video v = openVideo(25L * MIB);
        assertThatThrownBy(() -> service.partUrls(ALICE, v.getId(), List.of(4)))
                .isInstanceOfSatisfying(ApiException.class, e -> assertThat(e.code()).isEqualTo("INVALID_PART_NUMBER"));
    }

    @Test
    void partUrlsAreRefusedOnceTheUploadIsClosed() {
        Video v = openVideo(25L * MIB);
        v.setStatus(VideoStatus.UPLOADED);
        assertThatThrownBy(() -> service.partUrls(ALICE, v.getId(), List.of(1)))
                .isInstanceOfSatisfying(ApiException.class, e -> assertThat(e.code()).isEqualTo("UPLOAD_NOT_OPEN"));
    }

    @Test
    void partUrlsMarkTheUploadActive() {
        Video v = openVideo(25L * MIB);
        v.setStatus(VideoStatus.INITIATED);

        var res = service.partUrls(ALICE, v.getId(), List.of(3, 1, 1));

        assertThat(res.parts()).extracting("partNumber").containsExactly(1, 3); // sorted, de-duplicated
        assertThat(v.getStatus()).isEqualTo(VideoStatus.UPLOADING);
    }

    @Test
    void usersCannotTouchEachOthersUploadsButAdminsCan() {
        Video v = openVideo(25L * MIB);
        assertThatThrownBy(() -> service.partUrls(BOB, v.getId(), List.of(1)))
                .isInstanceOfSatisfying(ApiException.class, e -> assertThat(e.status().value()).isEqualTo(404));
        assertThat(service.partUrls(ADMIN, v.getId(), List.of(1)).parts()).hasSize(1);
    }

    // ---------------------------------------------------------------- resume
    @Test
    void resumeReportsOnlyTheMissingPartsAndTreatsTruncatedPartsAsMissing() {
        Video v = openVideo(25L * MIB); // parts: 10, 10, 5 MiB
        when(storage.listParts("raw", v.getRawKey(), "upload-1")).thenReturn(List.of(
                part(1, 10L * MIB),
                part(2, 4L * MIB)));  // truncated: must be re-sent

        var res = service.resume(ALICE, v.getId());

        assertThat(res.uploadActive()).isTrue();
        assertThat(res.uploadedParts()).extracting("partNumber").containsExactly(1);
        assertThat(res.missingParts()).containsExactly(2, 3);
        assertThat(res.parts()).extracting("partNumber").containsExactly(2, 3); // fresh URLs for missing parts only
    }

    @Test
    void resumeOfAFinishedUploadTellsTheClientToJustFollowTheStatus() {
        Video v = openVideo(25L * MIB);
        v.setStatus(VideoStatus.PROCESSING);

        var res = service.resume(ALICE, v.getId());

        assertThat(res.uploadActive()).isFalse();
        assertThat(res.status()).isEqualTo(VideoStatus.PROCESSING);
        verifyNoInteractions(storage);
    }

    @Test
    void resumeWhenTheS3UploadVanishedIsAConflict() {
        Video v = openVideo(25L * MIB);
        when(storage.listParts(any(), any(), any())).thenThrow(new UploadNotFoundException("upload-1", null));

        assertThatThrownBy(() -> service.resume(ALICE, v.getId()))
                .isInstanceOfSatisfying(ApiException.class, e -> assertThat(e.code()).isEqualTo("UPLOAD_NOT_FOUND"));
    }

    // ---------------------------------------------------------------- complete
    @Test
    void completeIsIdempotentOnceUploaded() {
        Video v = openVideo(25L * MIB);
        v.setStatus(VideoStatus.UPLOADED);
        VideoResponse existing = org.mockito.Mockito.mock(VideoResponse.class);
        when(mapper.toResponse(v)).thenReturn(existing);

        assertThat(service.complete(ALICE, v.getId(), null)).isSameAs(existing);
        assertThat(service.complete(ALICE, v.getId(), null)).isSameAs(existing);

        verifyNoInteractions(storage, jobs); // no second CompleteMultipartUpload, no second job
    }

    @Test
    void completeWithMissingPartsIsRejectedWithTheirNumbers() {
        Video v = openVideo(25L * MIB);
        when(storage.listParts(any(), any(), any())).thenReturn(List.of(part(1, 10L * MIB), part(3, 5L * MIB)));

        assertThatThrownBy(() -> service.complete(ALICE, v.getId(), null))
                .isInstanceOfSatisfying(ApiException.class, e -> {
                    assertThat(e.code()).isEqualTo("UPLOAD_INCOMPLETE");
                    assertThat(e.details()).containsEntry("missingParts", List.of(2));
                });
        verify(storage, never()).completeMultipartUpload(any(), any(), any(), any());
        verifyNoInteractions(jobs);
        assertThat(v.getStatus()).isEqualTo(VideoStatus.UPLOADING);
    }

    @Test
    void completeFinishesS3UploadMarksUploadedAndEnqueuesTheJobTogether() {
        Video v = openVideo(25L * MIB);
        when(storage.listParts(any(), any(), any()))
                .thenReturn(List.of(part(3, 5L * MIB), part(1, 10L * MIB), part(2, 10L * MIB))); // unordered
        when(storage.head("raw", v.getRawKey())).thenReturn(Optional.of(new StoredObject(25L * MIB, "\"final\"")));
        VideoResponse response = org.mockito.Mockito.mock(VideoResponse.class);
        when(mapper.toResponse(v)).thenReturn(response);

        assertThat(service.complete(ALICE, v.getId(),
                new CompleteUploadRequest(List.of(new CompleteUploadRequest.CompletedPartDto(2, "\"from-browser\""))))).isSameAs(response);

        @SuppressWarnings("unchecked")
        ArgumentCaptor<List<StoredPart>> parts = ArgumentCaptor.forClass(List.class);
        verify(storage).completeMultipartUpload(eq("raw"), eq(v.getRawKey()), eq("upload-1"), parts.capture());
        assertThat(parts.getValue()).extracting(StoredPart::partNumber).containsExactly(1, 2, 3);
        assertThat(parts.getValue().get(1).eTag()).isEqualTo("\"from-browser\""); // browser ETag wins when sent
        assertThat(parts.getValue().get(0).eTag()).isEqualTo("\"etag-1\"");        // otherwise ListParts' ETag

        assertThat(v.getStatus()).isEqualTo(VideoStatus.UPLOADED);
        assertThat(v.getUploadId()).isNull();
        verify(videos).save(v);
        verify(jobs).publish(v.getId());
    }

    @Test
    void completeRecoversWhenS3AlreadyFinishedButTheDatabaseCommitWasLost() {
        Video v = openVideo(25L * MIB);
        when(storage.listParts(any(), any(), any())).thenThrow(new UploadNotFoundException("upload-1", null));
        when(storage.head("raw", v.getRawKey())).thenReturn(Optional.of(new StoredObject(25L * MIB, "\"x\"")));
        when(mapper.toResponse(v)).thenReturn(org.mockito.Mockito.mock(VideoResponse.class));

        service.complete(ALICE, v.getId(), null);

        verify(storage, never()).completeMultipartUpload(any(), any(), any(), any());
        assertThat(v.getStatus()).isEqualTo(VideoStatus.UPLOADED);
        verify(jobs).publish(v.getId());
    }

    @Test
    void completeFailsCleanlyWhenTheUploadAndTheObjectAreBothGone() {
        Video v = openVideo(25L * MIB);
        when(storage.listParts(any(), any(), any())).thenThrow(new UploadNotFoundException("upload-1", null));
        when(storage.head(any(), any())).thenReturn(Optional.empty());

        assertThatThrownBy(() -> service.complete(ALICE, v.getId(), null))
                .isInstanceOfSatisfying(ApiException.class, e -> assertThat(e.code()).isEqualTo("UPLOAD_NOT_FOUND"));
        verifyNoInteractions(jobs);
    }

    @Test
    void abandonedUploadsCannotBeCompleted() {
        Video v = openVideo(25L * MIB);
        v.setStatus(VideoStatus.ABANDONED);
        assertThatThrownBy(() -> service.complete(ALICE, v.getId(), null))
                .isInstanceOfSatisfying(ApiException.class, e -> assertThat(e.code()).isEqualTo("UPLOAD_ABANDONED"));
    }

    // ---------------------------------------------------------------- abort
    @Test
    void abortAbortsTheMultipartUploadAndAbandonsTheVideo() {
        Video v = openVideo(25L * MIB);

        service.abort(ALICE, v.getId());

        verify(storage).abortMultipartUpload("raw", v.getRawKey(), "upload-1");
        assertThat(v.getStatus()).isEqualTo(VideoStatus.ABANDONED);
        assertThat(v.getUploadId()).isNull();
    }

    @Test
    void abortAfterCompletionIsRefused() {
        Video v = openVideo(25L * MIB);
        v.setStatus(VideoStatus.READY);
        assertThatThrownBy(() -> service.abort(ALICE, v.getId()))
                .isInstanceOfSatisfying(ApiException.class, e -> assertThat(e.code()).isEqualTo("UPLOAD_ALREADY_COMPLETED"));
    }

    // ---------------------------------------------------------------- pure helpers
    @Test
    void partMathHandlesExactMultiplesAndRemainders() {
        Video exact = new Video(UUID.randomUUID(), "a", "t");
        exact.setPartSize(10 * MIB);
        exact.setSizeBytes(20L * MIB);
        assertThat(exact.partCount()).isEqualTo(2);
        assertThat(UploadService.expectedPartSize(exact, 2)).isEqualTo(10L * MIB);

        exact.setSizeBytes(20L * MIB + 1);
        assertThat(exact.partCount()).isEqualTo(3);
        assertThat(UploadService.expectedPartSize(exact, 3)).isEqualTo(1);
    }
}
