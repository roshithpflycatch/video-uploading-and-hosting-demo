package com.example.transcoder.ffmpeg;

import com.example.transcoder.config.TranscoderProperties;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.util.concurrent.TimeUnit;
import org.springframework.stereotype.Component;

/** ffprobe wrapper: duration, resolution, frame rate, audio presence. */
@Component
public class MediaProbe {

    private final TranscoderProperties props;
    private final ObjectMapper mapper;

    public MediaProbe(TranscoderProperties props, ObjectMapper mapper) {
        this.props = props;
        this.mapper = mapper;
    }

    public MediaInfo probe(Path file) throws IOException, InterruptedException {
        Process p = new ProcessBuilder(props.ffmpeg().ffprobePath(), "-v", "error", "-print_format", "json",
                "-show_format", "-show_streams", file.toString())
                .redirectErrorStream(false).start();
        byte[] stdout = p.getInputStream().readAllBytes();
        byte[] stderr = p.getErrorStream().readAllBytes();
        if (!p.waitFor(60, TimeUnit.SECONDS)) {
            p.destroyForcibly();
            throw new IOException("ffprobe timed out");
        }
        if (p.exitValue() != 0) {
            throw new PermanentFailureException("Not a readable media file: " + new String(stderr, StandardCharsets.UTF_8).trim());
        }
        return parse(mapper.readTree(stdout));
    }

    static MediaInfo parse(JsonNode root) {
        JsonNode video = null;
        boolean audio = false;
        for (JsonNode s : root.path("streams")) {
            String type = s.path("codec_type").asText();
            boolean cover = s.path("disposition").path("attached_pic").asInt(0) == 1;
            if (type.equals("video") && video == null && !cover) video = s;
            if (type.equals("audio")) audio = true;
        }
        if (video == null) {
            throw new PermanentFailureException("The file contains no video stream");
        }
        int w = video.path("width").asInt();
        int h = video.path("height").asInt();
        if (w <= 0 || h <= 0) {
            throw new PermanentFailureException("Could not determine the video resolution");
        }
        if (isQuarterTurn(video)) { // phone footage: ffmpeg auto-rotates, so the output is the swapped size
            int t = w; w = h; h = t;
        }
        double duration = root.path("format").path("duration").asDouble(0);
        if (duration <= 0) duration = video.path("duration").asDouble(0);
        if (duration <= 0) {
            throw new PermanentFailureException("Could not determine the video duration");
        }
        double fps = parseRate(video.path("avg_frame_rate").asText(""));
        if (fps <= 0) fps = parseRate(video.path("r_frame_rate").asText(""));
        return new MediaInfo(duration, w, h, fps, audio);
    }

    private static boolean isQuarterTurn(JsonNode video) {
        double rotation = video.path("tags").path("rotate").asDouble(0);
        for (JsonNode sd : video.path("side_data_list")) {
            if (sd.has("rotation")) rotation = sd.get("rotation").asDouble();
        }
        long r = Math.abs(Math.round(rotation)) % 180;
        return r == 90;
    }

    static double parseRate(String rate) {
        if (rate == null || rate.isBlank()) return 0;
        try {
            if (rate.contains("/")) {
                String[] p = rate.split("/");
                double den = Double.parseDouble(p[1]);
                return den == 0 ? 0 : Double.parseDouble(p[0]) / den;
            }
            return Double.parseDouble(rate);
        } catch (NumberFormatException e) {
            return 0;
        }
    }
}
