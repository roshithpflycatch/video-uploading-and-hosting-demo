package com.example.transcoder.ffmpeg;

import com.example.transcoder.config.TranscoderProperties.Rung;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;

/**
 * Chooses which ladder rungs to encode. Rungs taller than the source are skipped (never upscale).
 * A source smaller than the lowest rung still gets exactly one rendition at its own size.
 */
public final class LadderPlanner {

    private LadderPlanner() {}

    public static List<Variant> plan(MediaInfo source, List<Rung> ladder) {
        List<Rung> sorted = ladder.stream().sorted(Comparator.comparingInt(Rung::height)).toList();
        int shortSide = source.shortSide();
        List<Variant> variants = new ArrayList<>();
        for (Rung rung : sorted) {
            if (rung.height() <= shortSide) {
                double scale = (double) rung.height() / shortSide;
                variants.add(new Variant(rung.name(), even(source.width() * scale), even(source.height() * scale),
                        rung.videoKbps()));
            }
        }
        if (variants.isEmpty()) {
            Rung lowest = sorted.get(0);
            variants.add(new Variant(shortSide + "p", even(source.width()), even(source.height()), lowest.videoKbps()));
        }
        return variants;
    }

    /** H.264 / yuv420p needs even dimensions. */
    static int even(double v) {
        int n = (int) Math.round(v);
        n -= n % 2;
        return Math.max(n, 2);
    }
}
