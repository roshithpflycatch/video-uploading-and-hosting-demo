package com.example.videoapi.controller;

import com.example.videoapi.dto.PageResponse;
import com.example.videoapi.dto.PlaybackResponse;
import com.example.videoapi.dto.StatusEvent;
import com.example.videoapi.dto.VideoResponse;
import com.example.videoapi.security.AuthenticatedUser;
import com.example.videoapi.service.PlaybackService;
import com.example.videoapi.service.VideoEventService;
import com.example.videoapi.service.VideoService;
import java.util.UUID;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.security.core.Authentication;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.ResponseStatus;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.servlet.mvc.method.annotation.SseEmitter;

@RestController
@RequestMapping("/api/videos")
public class VideoController {

    private final VideoService videos;
    private final PlaybackService playback;
    private final VideoEventService events;

    public VideoController(VideoService videos, PlaybackService playback, VideoEventService events) {
        this.videos = videos;
        this.playback = playback;
        this.events = events;
    }

    @GetMapping
    public PageResponse<VideoResponse> list(Authentication auth,
                                            @RequestParam(defaultValue = "0") int page,
                                            @RequestParam(defaultValue = "20") int size) {
        return videos.list(AuthenticatedUser.from(auth), page, size);
    }

    @GetMapping("/{id}")
    public VideoResponse get(Authentication auth, @PathVariable UUID id) {
        return videos.get(AuthenticatedUser.from(auth), id);
    }

    /** Status changes (UPLOADED -> PROCESSING n% -> READY) as Server-Sent Events. */
    @GetMapping(value = "/{id}/events", produces = MediaType.TEXT_EVENT_STREAM_VALUE)
    public ResponseEntity<SseEmitter> events(Authentication auth, @PathVariable UUID id) {
        VideoResponse current = videos.get(AuthenticatedUser.from(auth), id); // authorises + gives initial state
        SseEmitter emitter = events.subscribe(id,
                new StatusEvent(id, current.status(), current.progress(), current.error()));
        return ResponseEntity.ok()
                .header(HttpHeaders.CACHE_CONTROL, "no-cache")
                .header("X-Accel-Buffering", "no") // belt and braces for nginx
                .body(emitter);
    }

    @GetMapping("/{id}/playback")
    public PlaybackResponse playback(Authentication auth, @PathVariable UUID id) {
        return playback.playback(AuthenticatedUser.from(auth), id);
    }

    @DeleteMapping("/{id}")
    @ResponseStatus(HttpStatus.NO_CONTENT)
    public void delete(Authentication auth, @PathVariable UUID id) {
        videos.delete(AuthenticatedUser.from(auth), id);
    }
}
