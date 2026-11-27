package com.example.videoapi.service;

import com.example.videoapi.config.AppProperties;
import com.example.videoapi.domain.Video;
import com.example.videoapi.domain.VideoStatus;
import com.example.videoapi.dto.PageResponse;
import com.example.videoapi.dto.VideoResponse;
import com.example.videoapi.exception.ApiException;
import com.example.videoapi.repository.VideoRepository;
import com.example.videoapi.security.AuthenticatedUser;
import com.example.videoapi.storage.VideoStorage;
import java.util.List;
import java.util.UUID;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.data.domain.Page;
import org.springframework.data.domain.PageRequest;
import org.springframework.data.domain.Sort;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

@Service
public class VideoService {

    private static final Logger log = LoggerFactory.getLogger(VideoService.class);

    private final VideoRepository videos;
    private final VideoAccess access;
    private final VideoMapper mapper;
    private final VideoStorage storage;
    private final AppProperties props;

    public VideoService(VideoRepository videos, VideoAccess access, VideoMapper mapper, VideoStorage storage,
                        AppProperties props) {
        this.videos = videos;
        this.access = access;
        this.mapper = mapper;
        this.storage = storage;
        this.props = props;
    }

    @Transactional(readOnly = true)
    public PageResponse<VideoResponse> list(AuthenticatedUser user, int page, int size) {
        PageRequest pageable = PageRequest.of(Math.max(page, 0), Math.min(Math.max(size, 1), 100),
                Sort.by(Sort.Direction.DESC, "createdAt"));
        Page<Video> result = user.admin()
                ? videos.findByStatusNot(VideoStatus.ABANDONED, pageable)
                : videos.findByOwnerAndStatusNot(user.username(), VideoStatus.ABANDONED, pageable);
        return PageResponse.of(result, mapper.toResponses(result.getContent()));
    }

    @Transactional(readOnly = true)
    public VideoResponse get(AuthenticatedUser user, UUID id) {
        return mapper.toResponse(access.require(user, id));
    }

    /** Deletes DB rows (renditions/jobs cascade), the raw object and everything under hls/{id}/. */
    @Transactional
    public void delete(AuthenticatedUser user, UUID id) {
        Video video = access.requireForUpdate(user, id);
        if (video.getStatus() == VideoStatus.PROCESSING) {
            throw ApiException.conflict("VIDEO_PROCESSING", "The video is being transcoded; try again when it finishes");
        }
        String rawBucket = props.storage().s3().rawBucket();
        String hlsBucket = props.storage().s3().hlsBucket();

        if (video.getStatus().isUploadOpen() && video.getUploadId() != null) {
            storage.abortMultipartUpload(rawBucket, video.getRawKey(), video.getUploadId());
        }
        if (video.getRawKey() != null) {
            storage.deleteObject(rawBucket, video.getRawKey());
        }
        int removed = storage.deletePrefix(hlsBucket, id + "/");
        videos.delete(video);
        log.info("Deleted video={} owner={} (hls objects removed: {})", id, video.getOwner(), removed);
    }

    public List<VideoResponse> toResponses(List<Video> list) {
        return mapper.toResponses(list);
    }
}
