package com.example.transcoder.ffmpeg;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.fasterxml.jackson.databind.ObjectMapper;
import java.util.List;
import java.util.OptionalLong;
import org.junit.jupiter.api.Test;

class ParsersTest {

    private static final ObjectMapper JSON = new ObjectMapper();

    // ---- ffmpeg -progress ----------------------------------------------------------------
    @Test
    void progressLinesAreParsedAndConvertedToPercent() {
        assertThat(ProgressParser.outTimeMicros("out_time_us=6000000")).isEqualTo(OptionalLong.of(6_000_000));
        assertThat(ProgressParser.outTimeMicros("out_time_us=N/A")).isEmpty();
        assertThat(ProgressParser.outTimeMicros("frame=120")).isEmpty();
        assertThat(ProgressParser.outTimeMicros(null)).isEmpty();
        assertThat(ProgressParser.percent(30_000_000, 120)).isEqualTo(25);
        assertThat(ProgressParser.percent(999_999_999, 120)).isEqualTo(100);   // never above 100
        assertThat(ProgressParser.percent(-5, 120)).isZero();
        assertThat(ProgressParser.percent(1_000_000, 0)).isZero();             // unknown duration
    }

    // ---- master.m3u8 -----------------------------------------------------------------------
    @Test
    void masterPlaylistYieldsOneRenditionPerStreamInfWithTheAdvertisedBandwidth() {
        String master = """
                #EXTM3U
                #EXT-X-VERSION:7
                #EXT-X-STREAM-INF:BANDWIDTH=1020800,AVERAGE-BANDWIDTH=900000,RESOLUTION=640x360,CODECS="avc1.64001e,mp4a.40.2"
                360p/index.m3u8

                #EXT-X-STREAM-INF:BANDWIDTH=3220800,RESOLUTION=1280x720,CODECS="avc1.64001f,mp4a.40.2"
                720p/index.m3u8
                """;
        var parsed = MasterPlaylistParser.parse(master);
        assertThat(parsed).containsExactly(
                new MasterPlaylistParser.ParsedRendition("360p", "640x360", 1020800), // BANDWIDTH, not AVERAGE-BANDWIDTH
                new MasterPlaylistParser.ParsedRendition("720p", "1280x720", 3220800));
        assertThat(MasterPlaylistParser.parse("#EXTM3U\n")).isEmpty();
    }

    // ---- ffprobe ----------------------------------------------------------------------------
    private static MediaInfo probe(String json) throws Exception {
        return MediaProbe.parse(JSON.readTree(json));
    }

    @Test
    void probeExtractsDurationResolutionFrameRateAndAudio() throws Exception {
        MediaInfo info = probe("""
                {"streams":[
                  {"codec_type":"video","width":1920,"height":1080,"avg_frame_rate":"30000/1001"},
                  {"codec_type":"audio"}],
                 "format":{"duration":"120.500000"}}""");
        assertThat(info.width()).isEqualTo(1920);
        assertThat(info.height()).isEqualTo(1080);
        assertThat(info.durationSec()).isEqualTo(120.5);
        assertThat(info.fps()).isBetween(29.96, 29.98);
        assertThat(info.hasAudio()).isTrue();
    }

    @Test
    void probeIgnoresCoverArtAndDetectsSilentVideos() throws Exception {
        MediaInfo info = probe("""
                {"streams":[
                  {"codec_type":"video","width":500,"height":500,"disposition":{"attached_pic":1}},
                  {"codec_type":"video","width":1280,"height":720,"r_frame_rate":"25/1","avg_frame_rate":"0/0"}],
                 "format":{"duration":"10"}}""");
        assertThat(info.width()).isEqualTo(1280);
        assertThat(info.fps()).isEqualTo(25.0);   // falls back to r_frame_rate
        assertThat(info.hasAudio()).isFalse();
    }

    @Test
    void probeSwapsDimensionsForPhoneVideosRotatedByNinetyDegrees() throws Exception {
        MediaInfo info = probe("""
                {"streams":[{"codec_type":"video","width":1920,"height":1080,"avg_frame_rate":"30/1",
                  "side_data_list":[{"rotation":-90}]}],"format":{"duration":"5"}}""");
        assertThat(info.width()).isEqualTo(1080);
        assertThat(info.height()).isEqualTo(1920);
    }

    @Test
    void probeRejectsFilesWithoutVideoAsPermanentFailures() {
        assertThatThrownBy(() -> probe("{\"streams\":[{\"codec_type\":\"audio\"}],\"format\":{\"duration\":\"5\"}}"))
                .isInstanceOf(PermanentFailureException.class).hasMessageContaining("no video stream");
        assertThatThrownBy(() -> probe("{\"streams\":[{\"codec_type\":\"video\",\"width\":640,\"height\":360}],\"format\":{}}"))
                .isInstanceOf(PermanentFailureException.class).hasMessageContaining("duration");
    }

    @Test
    void frameRateFractionsAreParsedDefensively() {
        assertThat(MediaProbe.parseRate("30000/1001")).isBetween(29.96, 29.98);
        assertThat(MediaProbe.parseRate("25")).isEqualTo(25.0);
        assertThat(MediaProbe.parseRate("0/0")).isZero();
        assertThat(MediaProbe.parseRate("garbage")).isZero();
        assertThat(MediaProbe.parseRate("")).isZero();
        assertThat(List.of(MediaProbe.parseRate(null))).containsExactly(0.0);
    }
}
