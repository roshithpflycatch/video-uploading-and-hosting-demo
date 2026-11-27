package com.example.videoapi.service;

import com.example.videoapi.config.AppProperties;
import com.example.videoapi.domain.JobStatus;
import com.example.videoapi.domain.Rendition;
import com.example.videoapi.domain.TranscodeJob;
import com.example.videoapi.domain.Video;
import com.example.videoapi.domain.VideoStatus;
import com.example.videoapi.dto.RenditionDto;
import com.example.videoapi.dto.VideoResponse;
import com.example.videoapi.repository.RenditionRepository;
import com.example.videoapi.repository.TranscodeJobRepository;
import com.example.videoapi.security.HlsUrlSigner;
import java.util.Collection;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.function.Function;
import java.util.stream.Collectors;
import org.springframework.stereotype.Component;

@Component
public class VideoMapper {

    private final RenditionRepository renditions;
    private final TranscodeJobRepository jobs;
    private final HlsUrlSigner signer;
    private final AppProperties props;

    public VideoMapper(RenditionRepository renditions, TranscodeJobRepository jobs, HlsUrlSigner signer,
                       AppProperties props) {
        this.renditions = renditions;
        this.jobs = jobs;
        this.signer = signer;
        this.props = props;
    }

    public VideoResponse toResponse(Video video) {
        return toResponses(List.of(video)).get(0);
    }

    /** Batch mapping: two extra queries regardless of page size. */
    public List<VideoResponse> toResponses(Collection<Video> videos) {
        if (videos.isEmpty()) {
            return List.of();
        }
        List<UUID> ids = videos.stream().map(Video::getId).toList();
        Map<UUID, List<Rendition>> byVideo = renditions.findByVideoIdInOrderByBandwidthAsc(ids).stream()
                .collect(Collectors.groupingBy(Rendition::getVideoId));
        Map<UUID, TranscodeJob> latestJob = jobs.findLatestByVideoIds(ids).stream()
                .collect(Collectors.toMap(TranscodeJob::getVideoId, Function.identity(), (a, b) -> a));

        return videos.stream().map(v -> {
            TranscodeJob job = latestJob.get(v.getId());
            List<RenditionDto> rs = byVideo.getOrDefault(v.getId(), List.of()).stream()
                    .map(r -> new RenditionDto(r.getName(), r.getResolution(), r.getBandwidth()))
                    .toList();
            return new VideoResponse(v.getId(), v.getTitle(), v.getOwner(), v.getStatus(), progress(v, job),
                    v.getSizeBytes(), v.getDurationSec(), v.getWidth(), v.getHeight(), v.getOriginalFilename(),
                    thumbnailUrl(v), rs, error(v, job), v.getCreatedAt(), v.getUpdatedAt(), v.getReadyAt());
        }).toList();
    }

    static int progress(Video v, TranscodeJob job) {
        if (v.getStatus() == VideoStatus.READY) return 100;
        return job == null ? 0 : job.getProgress();
    }

    static String error(Video v, TranscodeJob job) {
        if (v.getStatus() != VideoStatus.FAILED && (job == null || job.getStatus() != JobStatus.QUEUED)) {
            return null;
        }
        return job == null ? null : job.getLastError();
    }

    private String thumbnailUrl(Video v) {
        if (v.getStatus() != VideoStatus.READY || v.getHlsPath() == null) {
            return null;
        }
        return signer.sign(v.getId(), v.getHlsPath() + "thumbnail.jpg", props.playback().thumbnailTtl()).url();
    }
}
