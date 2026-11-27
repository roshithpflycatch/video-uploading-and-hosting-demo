package com.example.transcoder.ffmpeg;

import java.util.ArrayList;
import java.util.List;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Reads the master.m3u8 that ffmpeg wrote so the database always records exactly what the player
 * will be told (BANDWIDTH / RESOLUTION per rendition).
 */
public final class MasterPlaylistParser {

    public record ParsedRendition(String name, String resolution, int bandwidth) {}

    private static final Pattern BANDWIDTH = Pattern.compile("(?<![A-Z-])BANDWIDTH=(\\d+)");
    private static final Pattern RESOLUTION = Pattern.compile("RESOLUTION=(\\d+x\\d+)");

    private MasterPlaylistParser() {}

    public static List<ParsedRendition> parse(String master) {
        List<ParsedRendition> result = new ArrayList<>();
        String[] lines = master.split("\\R");
        for (int i = 0; i < lines.length - 1; i++) {
            if (!lines[i].startsWith("#EXT-X-STREAM-INF:")) continue;
            Matcher bw = BANDWIDTH.matcher(lines[i]);
            Matcher res = RESOLUTION.matcher(lines[i]);
            String uri = lines[i + 1].trim();
            if (!bw.find() || !res.find() || uri.isEmpty() || uri.startsWith("#")) continue;
            String name = uri.contains("/") ? uri.substring(0, uri.indexOf('/')) : uri;
            result.add(new ParsedRendition(name, res.group(1), Integer.parseInt(bw.group(1))));
        }
        return result;
    }
}
