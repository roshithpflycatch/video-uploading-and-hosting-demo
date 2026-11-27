package com.example.transcoder.ffmpeg;

import java.util.OptionalLong;

/** Parses the key=value lines emitted by {@code ffmpeg -progress pipe:1}. */
public final class ProgressParser {

    private ProgressParser() {}

    /** @return encoded media time in microseconds, if the line carries it */
    public static OptionalLong outTimeMicros(String line) {
        if (line == null) return OptionalLong.empty();
        // ffmpeg prints both out_time_us and (historically mis-named, but also microseconds) out_time_ms
        String prefix = line.startsWith("out_time_us=") ? "out_time_us=" : null;
        if (prefix == null) return OptionalLong.empty();
        String value = line.substring(prefix.length()).trim();
        try {
            long micros = Long.parseLong(value);
            return micros < 0 ? OptionalLong.empty() : OptionalLong.of(micros);
        } catch (NumberFormatException e) {
            return OptionalLong.empty(); // "N/A" at the very start
        }
    }

    /** Percentage 0..100 of {@code durationSec} that has been encoded. */
    public static int percent(long outTimeMicros, double durationSec) {
        if (durationSec <= 0) return 0;
        double pct = outTimeMicros / 1_000_000.0 / durationSec * 100.0;
        return (int) Math.max(0, Math.min(100, Math.floor(pct)));
    }
}
