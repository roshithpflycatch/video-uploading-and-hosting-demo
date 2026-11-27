package com.example.videoapi.service;

import com.example.videoapi.domain.Video;
import com.example.videoapi.exception.ApiException;
import com.example.videoapi.repository.VideoRepository;
import com.example.videoapi.security.AuthenticatedUser;
import java.util.UUID;
import org.springframework.stereotype.Component;

/** Centralised ownership rule: users see only their videos, admins everything. */
@Component
public class VideoAccess {

    private final VideoRepository videos;

    public VideoAccess(VideoRepository videos) {
        this.videos = videos;
    }

    public Video require(AuthenticatedUser user, UUID id) {
        return check(user, videos.findById(id).orElseThrow(() -> ApiException.notFound("Video")));
    }

    public Video requireForUpdate(AuthenticatedUser user, UUID id) {
        return check(user, videos.findByIdForUpdate(id).orElseThrow(() -> ApiException.notFound("Video")));
    }

    private Video check(AuthenticatedUser user, Video video) {
        // 404 rather than 403: do not reveal that someone else's video id exists.
        if (!user.canAccess(video.getOwner())) {
            throw ApiException.notFound("Video");
        }
        return video;
    }
}
