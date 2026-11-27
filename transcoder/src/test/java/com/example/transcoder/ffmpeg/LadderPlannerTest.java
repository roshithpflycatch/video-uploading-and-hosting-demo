package com.example.transcoder.ffmpeg;

import static org.assertj.core.api.Assertions.assertThat;

import com.example.transcoder.config.TranscoderProperties.Rung;
import java.util.List;
import org.junit.jupiter.api.Test;

class LadderPlannerTest {

    private static final List<Rung> LADDER = List.of(
            new Rung("1080p", 1080, 5000), new Rung("360p", 360, 800), new Rung("720p", 720, 2800)); // unsorted on purpose

    private static MediaInfo src(int w, int h) {
        return new MediaInfo(120, w, h, 30, true);
    }

    @Test
    void fullHdSourceGetsTheWholeLadderSortedAscending() {
        List<Variant> v = LadderPlanner.plan(src(1920, 1080), LADDER);
        assertThat(v).extracting(Variant::name).containsExactly("360p", "720p", "1080p");
        assertThat(v).extracting(Variant::videoKbps).containsExactly(800, 2800, 5000);
        assertThat(v).extracting(x -> x.width() + "x" + x.height()).containsExactly("640x360", "1280x720", "1920x1080");
    }

    @Test
    void renditionsAboveTheSourceResolutionAreSkipped() {
        assertThat(LadderPlanner.plan(src(1280, 720), LADDER)).extracting(Variant::name).containsExactly("360p", "720p");
        assertThat(LadderPlanner.plan(src(854, 480), LADDER)).extracting(Variant::name).containsExactly("360p");
        assertThat(LadderPlanner.plan(src(640, 360), LADDER)).extracting(Variant::name).containsExactly("360p");
    }

    @Test
    void aSourceBelowTheLowestRungStillProducesOneRenditionAtItsOwnSize() {
        List<Variant> v = LadderPlanner.plan(src(426, 240), LADDER);
        assertThat(v).hasSize(1);
        assertThat(v.get(0).name()).isEqualTo("240p");
        assertThat(v.get(0).width()).isEqualTo(426);
        assertThat(v.get(0).height()).isEqualTo(240);
        assertThat(v.get(0).videoKbps()).isEqualTo(800);
    }

    @Test
    void portraitVideosAreRatedByTheirShortSideAndKeepTheirAspectRatio() {
        List<Variant> v = LadderPlanner.plan(src(1080, 1920), LADDER);
        assertThat(v).extracting(Variant::name).containsExactly("360p", "720p", "1080p");
        assertThat(v.get(0).width()).isEqualTo(360);
        assertThat(v.get(0).height()).isEqualTo(640);
    }

    @Test
    void dimensionsAreAlwaysEvenBecauseH264NeedsIt() {
        for (Variant v : LadderPlanner.plan(src(1278, 719), LADDER)) {
            assertThat(v.width() % 2).isZero();
            assertThat(v.height() % 2).isZero();
        }
        assertThat(LadderPlanner.even(1.0)).isEqualTo(2);
        assertThat(LadderPlanner.even(641)).isEqualTo(640);
    }
}
