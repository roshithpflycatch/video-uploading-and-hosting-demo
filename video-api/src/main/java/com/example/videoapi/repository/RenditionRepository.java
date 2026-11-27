package com.example.videoapi.repository;

import com.example.videoapi.domain.Rendition;
import java.util.Collection;
import java.util.List;
import java.util.UUID;
import org.springframework.data.jpa.repository.JpaRepository;

public interface RenditionRepository extends JpaRepository<Rendition, Long> {
    List<Rendition> findByVideoIdOrderByBandwidthAsc(UUID videoId);

    List<Rendition> findByVideoIdInOrderByBandwidthAsc(Collection<UUID> videoIds);
}
