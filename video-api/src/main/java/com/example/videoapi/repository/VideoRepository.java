package com.example.videoapi.repository;

import com.example.videoapi.domain.Video;
import com.example.videoapi.domain.VideoStatus;
import jakarta.persistence.LockModeType;
import java.time.Instant;
import java.util.Collection;
import java.util.List;
import java.util.Optional;
import java.util.UUID;
import org.springframework.data.domain.Page;
import org.springframework.data.domain.Pageable;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Lock;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;

public interface VideoRepository extends JpaRepository<Video, UUID> {

    Page<Video> findByOwnerAndStatusNot(String owner, VideoStatus status, Pageable pageable);

    Page<Video> findByStatusNot(VideoStatus status, Pageable pageable);

    /** Row lock used to serialise concurrent "complete" calls (makes completion idempotent). */
    @Lock(LockModeType.PESSIMISTIC_WRITE)
    @Query("select v from Video v where v.id = :id")
    Optional<Video> findByIdForUpdate(@Param("id") UUID id);

    List<Video> findTop100ByStatusInAndUpdatedAtBefore(Collection<VideoStatus> statuses, Instant before);

    List<Video> findTop100ByStatusAndReadyAtBeforeAndRawDeletedAtIsNullAndRawKeyIsNotNull(
            VideoStatus status, Instant before);

    /** Lightweight projection for the SSE poller: status plus the latest job's progress / error. */
    @Query(value = """
            SELECT v.id AS id,
                   v.status AS status,
                   COALESCE((SELECT j.progress FROM transcode_job j WHERE j.video_id = v.id ORDER BY j.id DESC LIMIT 1), 0) AS progress,
                   (SELECT j.last_error FROM transcode_job j WHERE j.video_id = v.id ORDER BY j.id DESC LIMIT 1) AS error
            FROM video v WHERE v.id IN (:ids)
            """, nativeQuery = true)
    List<StatusSnapshot> findStatusSnapshots(@Param("ids") Collection<UUID> ids);

    interface StatusSnapshot {
        UUID getId();
        String getStatus();
        Integer getProgress();
        String getError();
    }
}
