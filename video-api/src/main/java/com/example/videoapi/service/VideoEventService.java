package com.example.videoapi.service;

import com.example.videoapi.domain.VideoStatus;
import com.example.videoapi.dto.StatusEvent;
import com.example.videoapi.repository.VideoRepository;
import java.io.IOException;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArraySet;
import java.util.concurrent.atomic.AtomicReference;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Service;
import org.springframework.web.servlet.mvc.method.annotation.SseEmitter;

/**
 * Server-Sent Events hub. The transcoder updates the shared database (it has no channel to this
 * process), so one poller queries status + progress of the currently-watched videos and pushes
 * changes. The cost is a single indexed query per interval regardless of how many viewers there are.
 */
@Service
public class VideoEventService {

    private static final Logger log = LoggerFactory.getLogger(VideoEventService.class);
    private static final Duration EMITTER_TIMEOUT = Duration.ofMinutes(30);

    private final VideoRepository videos;
    private final Map<UUID, Set<Subscriber>> subscribers = new ConcurrentHashMap<>();

    public VideoEventService(VideoRepository videos) {
        this.videos = videos;
    }

    public SseEmitter subscribe(UUID videoId, StatusEvent initial) {
        SseEmitter emitter = new SseEmitter(EMITTER_TIMEOUT.toMillis());
        Subscriber sub = new Subscriber(emitter, new AtomicReference<>(initial));
        Set<Subscriber> set = subscribers.computeIfAbsent(videoId, k -> new CopyOnWriteArraySet<>());
        set.add(sub);
        Runnable cleanup = () -> remove(videoId, sub);
        emitter.onCompletion(cleanup);
        emitter.onTimeout(emitter::complete);
        emitter.onError(e -> cleanup.run());
        if (!send(sub, initial)) {
            cleanup.run();
        } else if (isTerminal(initial)) {
            emitter.complete();
        }
        return emitter;
    }

    @Scheduled(fixedDelayString = "${app.events.poll-interval}")
    public void poll() {
        if (subscribers.isEmpty()) {
            return;
        }
        try {
            List<VideoRepository.StatusSnapshot> snapshots = videos.findStatusSnapshots(Set.copyOf(subscribers.keySet()));
            Set<UUID> seen = new java.util.HashSet<>();
            for (VideoRepository.StatusSnapshot snap : snapshots) {
                seen.add(snap.getId());
                StatusEvent event = new StatusEvent(snap.getId(), VideoStatus.valueOf(snap.getStatus()),
                        snap.getProgress() == null ? 0 : snap.getProgress(), snap.getError());
                publish(snap.getId(), event);
            }
            // Videos deleted while being watched: close their streams.
            for (UUID id : subscribers.keySet()) {
                if (!seen.contains(id)) {
                    Set<Subscriber> gone = subscribers.remove(id);
                    if (gone != null) gone.forEach(s -> s.emitter.complete());
                }
            }
        } catch (RuntimeException e) {
            log.warn("SSE poll failed: {}", e.toString());
        }
    }

    @Scheduled(fixedDelayString = "${app.events.heartbeat-interval}")
    public void heartbeat() {
        subscribers.values().forEach(set -> set.forEach(sub -> {
            try {
                sub.emitter.send(SseEmitter.event().comment("keep-alive"));
            } catch (IOException | IllegalStateException e) {
                sub.emitter.completeWithError(e);
            }
        }));
    }

    void publish(UUID videoId, StatusEvent event) {
        Set<Subscriber> set = subscribers.get(videoId);
        if (set == null) return;
        for (Subscriber sub : set) {
            if (event.equals(sub.last.get())) continue; // unchanged
            sub.last.set(event);
            if (send(sub, event) && isTerminal(event)) {
                sub.emitter.complete();
            }
        }
    }

    private boolean send(Subscriber sub, StatusEvent event) {
        try {
            sub.emitter.send(SseEmitter.event().name("status").data(event));
            return true;
        } catch (IOException | IllegalStateException e) {
            sub.emitter.completeWithError(e);
            return false;
        }
    }

    private static boolean isTerminal(StatusEvent e) {
        return e.status().isTerminal();
    }

    private void remove(UUID videoId, Subscriber sub) {
        subscribers.computeIfPresent(videoId, (k, set) -> {
            set.remove(sub);
            return set.isEmpty() ? null : set;
        });
    }

    int subscriberCount() {
        return subscribers.values().stream().mapToInt(Set::size).sum();
    }

    private record Subscriber(SseEmitter emitter, AtomicReference<StatusEvent> last) {}
}
