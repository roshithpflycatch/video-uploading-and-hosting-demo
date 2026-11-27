package com.example.transcoder.ffmpeg;

import static org.assertj.core.api.Assertions.assertThat;

import com.example.transcoder.config.TranscoderProperties;
import java.nio.file.Path;
import java.util.List;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;

class FfmpegCommandBuilderTest {

    private static final TranscoderProperties.Ffmpeg CFG =
            new TranscoderProperties.Ffmpeg("ffmpeg", "ffprobe", "veryfast", 6, 128);
    private static final List<Variant> VARIANTS = List.of(
            new Variant("360p", 640, 360, 800), new Variant("720p", 1280, 720, 2800), new Variant("1080p", 1920, 1080, 5000));

    private static List<String> build(MediaInfo info, List<Variant> variants) {
        return FfmpegCommandBuilder.hls(CFG, Path.of("/w/source.bin"), Path.of("/w/out"), info, variants, 2);
    }

    private static String valueAfter(List<String> cmd, String flag) {
        return cmd.get(cmd.indexOf(flag) + 1);
    }

    @ParameterizedTest
    @CsvSource({"30,180", "25,150", "60,360", "29.97,180", "23.976,144", "0,180", "500,180"})
    void keyframeIntervalIsFpsTimesSegmentLengthWithAFallbackFor30fps(double fps, int expectedGop) {
        assertThat(FfmpegCommandBuilder.gopSize(new MediaInfo(60, 1920, 1080, fps, true), 6)).isEqualTo(expectedGop);
    }

    @Test
    void allRenditionsShareOneFixedKeyframeIntervalSoSegmentsAlign() {
        List<String> cmd = build(new MediaInfo(120, 1920, 1080, 30, true), VARIANTS);

        assertThat(valueAfter(cmd, "-g")).isEqualTo("180");
        assertThat(valueAfter(cmd, "-keyint_min")).isEqualTo("180");
        assertThat(valueAfter(cmd, "-sc_threshold")).isEqualTo("0");
        // these are global (not per-stream) options, i.e. identical for every rendition
        assertThat(cmd).doesNotContain("-g:v:0", "-g:v:1");
        assertThat(cmd.indexOf("-g")).isEqualTo(cmd.lastIndexOf("-g"));
    }

    @Test
    void producesSixSecondFmp4VodHlsWithAMasterPlaylist() {
        List<String> cmd = build(new MediaInfo(120, 1920, 1080, 30, true), VARIANTS);

        assertThat(valueAfter(cmd, "-f")).isEqualTo("hls");
        assertThat(valueAfter(cmd, "-hls_time")).isEqualTo("6");
        assertThat(valueAfter(cmd, "-hls_segment_type")).isEqualTo("fmp4");
        assertThat(valueAfter(cmd, "-hls_playlist_type")).isEqualTo("vod");
        assertThat(valueAfter(cmd, "-master_pl_name")).isEqualTo("master.m3u8");
        assertThat(valueAfter(cmd, "-hls_segment_filename")).endsWith("%v/seg_%05d.m4s");
        assertThat(cmd.get(cmd.size() - 1)).endsWith("%v/index.m3u8");
    }

    @Test
    void usesTheConfiguredBitrateLadder() {
        List<String> cmd = build(new MediaInfo(120, 1920, 1080, 30, true), VARIANTS);

        assertThat(valueAfter(cmd, "-b:v:0")).isEqualTo("800k");
        assertThat(valueAfter(cmd, "-b:v:1")).isEqualTo("2800k");
        assertThat(valueAfter(cmd, "-b:v:2")).isEqualTo("5000k");
        assertThat(valueAfter(cmd, "-maxrate:v:1")).isEqualTo("2996k"); // 1.07 x
        assertThat(valueAfter(cmd, "-bufsize:v:1")).isEqualTo("5600k"); // 2 x
    }

    @Test
    void decodesOnceAndScalesEachRendition() {
        String graph = FfmpegCommandBuilder.filterGraph(VARIANTS);
        assertThat(graph).startsWith("[0:v:0]split=3[s0][s1][s2]");
        assertThat(graph).contains("[s0]scale=640:360", "[s1]scale=1280:720", "[s2]scale=1920:1080");
        assertThat(graph).contains("[v0]", "[v1]", "[v2]");
    }

    @Test
    void audioIsMappedPerRenditionWhenTheSourceHasAudio() {
        List<String> cmd = build(new MediaInfo(120, 1920, 1080, 30, true), VARIANTS);

        assertThat(cmd.stream().filter("0:a:0"::equals)).hasSize(3);
        assertThat(valueAfter(cmd, "-var_stream_map"))
                .isEqualTo("v:0,a:0,name:360p v:1,a:1,name:720p v:2,a:2,name:1080p");
        assertThat(cmd).contains("-c:a");
    }

    @Test
    void silentSourcesAreHandledWithoutAudioMappings() {
        List<String> cmd = build(new MediaInfo(120, 1280, 720, 30, false), VARIANTS.subList(0, 2));

        assertThat(cmd).doesNotContain("0:a:0", "-c:a");
        assertThat(valueAfter(cmd, "-var_stream_map")).isEqualTo("v:0,name:360p v:1,name:720p");
    }

    @Test
    void thumbnailIsTakenEarlyButNeverBeyondTheVideo() {
        List<String> shortClip = FfmpegCommandBuilder.thumbnail(CFG, Path.of("/s"), Path.of("/t.jpg"), 10);
        List<String> longClip = FfmpegCommandBuilder.thumbnail(CFG, Path.of("/s"), Path.of("/t.jpg"), 3600);

        assertThat(valueAfter(shortClip, "-ss")).isEqualTo("2.00");
        assertThat(valueAfter(longClip, "-ss")).isEqualTo("5.00");
        assertThat(shortClip).contains("-frames:v", "1");
    }
}
