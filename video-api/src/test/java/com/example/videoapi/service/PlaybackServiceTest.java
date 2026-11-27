package com.example.videoapi.service;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import com.example.videoapi.domain.Video;
import com.example.videoapi.domain.VideoStatus;
import com.example.videoapi.exception.ApiException;
import com.example.videoapi.repository.RenditionRepository;
import com.example.videoapi.repository.VideoRepository;
import com.example.videoapi.security.AuthenticatedUser;
import com.example.videoapi.security.HlsUrlSigner;
import com.example.videoapi.support.TestProps;
import java.time.Clock;
import java.time.Duration;
import java.util.List;
import java.util.Optional;
import java.util.UUID;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

class PlaybackServiceTest {

    private final VideoRepository videos = mock(VideoRepository.class);
    private final RenditionRepository renditions = mock(RenditionRepository.class);
    private final PlaybackService service = new PlaybackService(new VideoAccess(videos), renditions,
            new HlsUrlSigner(TestProps.create(), Clock.systemUTC()), TestProps.create());

    @ParameterizedTest
    @ValueSource(doubles = {0, 20, 120, 3600, 7200, 36000, 86400})
    void tokenAlwaysOutlivesTheVideo(double durationSec) {
        assertThat(service.ttlFor(durationSec).toSeconds()).isGreaterThan((long) durationSec);
    }

    @Test
    void shortVideosStillGetTheMinimumTtl() {
        assertThat(service.ttlFor(20.0)).isEqualTo(Duration.ofHours(2));
        assertThat(service.ttlFor(null)).isEqualTo(Duration.ofHours(2));
    }

    @Test
    void playbackIsRefusedUntilTheVideoIsReady() {
        Video video = new Video(UUID.randomUUID(), "alice", "t");
        video.setStatus(VideoStatus.PROCESSING);
        when(videos.findById(video.getId())).thenReturn(Optional.of(video));

        assertThatThrownBy(() -> service.playback(new AuthenticatedUser("alice", false), video.getId()))
                .isInstanceOfSatisfying(ApiException.class, e -> assertThat(e.code()).isEqualTo("VIDEO_NOT_READY"));
    }

    @Test
    void readyVideoGetsASignedMasterUrlForItsOwnDirectory() {
        Video video = new Video(UUID.randomUUID(), "alice", "t");
        video.setStatus(VideoStatus.READY);
        video.setHlsPath(video.getId() + "/v1/");
        video.setDurationSec(90.0);
        when(videos.findById(video.getId())).thenReturn(Optional.of(video));
        when(renditions.findByVideoIdOrderByBandwidthAsc(video.getId())).thenReturn(List.of());

        var response = service.playback(new AuthenticatedUser("alice", false), video.getId());

        assertThat(response.url()).startsWith("/hls/").endsWith("/" + video.getId() + "/v1/master.m3u8");
        assertThat(response.expiresAt()).isAfter(java.time.Instant.now().plusSeconds(90));
    }

    @Test
    void anotherUsersVideoLooksNonExistent() {
        Video video = new Video(UUID.randomUUID(), "alice", "t");
        video.setStatus(VideoStatus.READY);
        when(videos.findById(video.getId())).thenReturn(Optional.of(video));

        assertThatThrownBy(() -> service.playback(new AuthenticatedUser("bob", false), video.getId()))
                .isInstanceOfSatisfying(ApiException.class, e -> assertThat(e.status().value()).isEqualTo(404));
    }
}
