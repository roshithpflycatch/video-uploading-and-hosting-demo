package com.example.videoapi.repository;

import com.example.videoapi.domain.TranscodeJob;
import java.util.Collection;
import java.util.List;
import java.util.Optional;
import java.util.UUID;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;

public interface TranscodeJobRepository extends JpaRepository<TranscodeJob, Long> {

    Optional<TranscodeJob> findFirstByVideoIdOrderByIdDesc(UUID videoId);

    List<TranscodeJob> findByVideoId(UUID videoId);

    /** Latest job per video, for list views. */
    @Query("""
            select j from TranscodeJob j
            where j.id in (select max(j2.id) from TranscodeJob j2 where j2.videoId in :videoIds group by j2.videoId)
            """)
    List<TranscodeJob> findLatestByVideoIds(@Param("videoIds") Collection<UUID> videoIds);
}
