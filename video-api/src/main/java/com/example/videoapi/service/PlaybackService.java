package com.example.videoapi.service;

import com.example.videoapi.config.AppProperties;
import com.example.videoapi.domain.Rendition;
import com.example.videoapi.domain.Video;
import com.example.videoapi.domain.VideoStatus;
import com.example.videoapi.dto.PlaybackResponse;
import com.example.videoapi.dto.RenditionDto;
import com.example.videoapi.exception.ApiException;
import com.example.videoapi.repository.RenditionRepository;
import com.example.videoapi.security.AuthenticatedUser;
import com.example.videoapi.security.HlsUrlSigner;
import java.time.Duration;
import java.util.List;
import java.util.UUID;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

/** Playback authorisation: the API signs a URL, nginx validates it and serves the segments. */
@Service
public class PlaybackService {

    private final VideoAccess access;
    private final RenditionRepository renditions;
    private final HlsUrlSigner signer;
    private final AppProperties props;

    public PlaybackService(VideoAccess access, RenditionRepository renditions, HlsUrlSigner signer,
                           AppProperties props) {
        this.access = access;
        this.renditions = renditions;
        this.signer = signer;
        this.props = props;
    }

    @Transactional(readOnly = true)
    public PlaybackResponse playback(AuthenticatedUser user, UUID id) {
        Video video = access.require(user, id);
        if (video.getStatus() != VideoStatus.READY || video.getHlsPath() == null) {
            throw ApiException.conflict("VIDEO_NOT_READY", "Video is " + video.getStatus() + ", not READY");
        }
        HlsUrlSigner.SignedUrl signed = signer.sign(id, video.getHlsPath() + "master.m3u8", ttlFor(video.getDurationSec()));
        List<RenditionDto> rs = renditions.findByVideoIdOrderByBandwidthAsc(id).stream()
                .map((Rendition r) -> new RenditionDto(r.getName(), r.getResolution(), r.getBandwidth()))
                .toList();
        return new PlaybackResponse(signed.url(), signed.expiresAt(), video.getDurationSec(), rs);
    }

    /** Always longer than the video itself: max(minTtl, duration * multiplier + extra). */
    Duration ttlFor(Double durationSec) {
        AppProperties.Playback p = props.playback();
        double seconds = durationSec == null ? 0 : durationSec;
        Duration byLength = Duration.ofSeconds((long) Math.ceil(seconds * p.durationMultiplier())).plus(p.extraTtl());
        return byLength.compareTo(p.minTtl()) > 0 ? byLength : p.minTtl();
    }
}
