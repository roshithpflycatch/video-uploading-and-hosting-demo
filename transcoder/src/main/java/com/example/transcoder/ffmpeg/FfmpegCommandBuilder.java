package com.example.transcoder.ffmpeg;

import com.example.transcoder.config.TranscoderProperties;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;

/**
 * Builds ONE ffmpeg invocation that decodes the source once and writes every rendition as fMP4 HLS.
 *
 * <p>All renditions share an identical, fixed keyframe interval ({@code -g == -keyint_min == fps *
 * segmentSeconds}, scene-cut detection off), so every segment boundary lines up across renditions -
 * a requirement for glitch-free adaptive bitrate switching.
 */
public final class FfmpegCommandBuilder {

    private FfmpegCommandBuilder() {}

    public static int gopSize(MediaInfo info, int segmentSeconds) {
        double fps = info.fps() > 0 && info.fps() <= 120 ? info.fps() : 30.0;
        return Math.max(1, (int) Math.round(fps * segmentSeconds));
    }

    public static List<String> hls(TranscoderProperties.Ffmpeg cfg, Path source, Path outDir, MediaInfo info,
                                   List<Variant> variants, int threads) {
        int gop = gopSize(info, cfg.segmentSeconds());
        boolean audio = info.hasAudio();
        List<String> cmd = new ArrayList<>(List.of(
                cfg.ffmpegPath(), "-hide_banner", "-nostdin", "-y", "-loglevel", "info",
                "-progress", "pipe:1", "-nostats",
                "-threads", String.valueOf(threads),
                "-i", source.toString()));

        cmd.add("-filter_complex");
        cmd.add(filterGraph(variants));
        for (int i = 0; i < variants.size(); i++) {
            cmd.addAll(List.of("-map", "[v" + i + "]"));
        }
        if (audio) {
            for (int i = 0; i < variants.size(); i++) {
                cmd.addAll(List.of("-map", "0:a:0"));
            }
        }

        cmd.addAll(List.of(
                "-c:v", "libx264", "-preset", cfg.preset(), "-profile:v", "high", "-pix_fmt", "yuv420p",
                "-g", String.valueOf(gop), "-keyint_min", String.valueOf(gop), "-sc_threshold", "0"));
        for (int i = 0; i < variants.size(); i++) {
            int kbps = variants.get(i).videoKbps();
            cmd.addAll(List.of(
                    "-b:v:" + i, kbps + "k",
                    "-maxrate:v:" + i, Math.round(kbps * 1.07) + "k",
                    "-bufsize:v:" + i, (kbps * 2) + "k"));
        }
        if (audio) {
            cmd.addAll(List.of("-c:a", "aac", "-b:a", cfg.audioKbps() + "k", "-ac", "2", "-ar", "48000"));
        }

        cmd.addAll(List.of(
                "-f", "hls",
                "-hls_time", String.valueOf(cfg.segmentSeconds()),
                "-hls_playlist_type", "vod",
                "-hls_list_size", "0",
                "-hls_segment_type", "fmp4",
                "-hls_fmp4_init_filename", "init.mp4",
                "-hls_flags", "independent_segments",
                "-hls_segment_filename", outDir.resolve("%v").resolve("seg_%05d.m4s").toString(),
                "-master_pl_name", "master.m3u8",
                "-var_stream_map", varStreamMap(variants, audio),
                outDir.resolve("%v").resolve("index.m3u8").toString()));
        return cmd;
    }

    static String filterGraph(List<Variant> variants) {
        StringBuilder g = new StringBuilder("[0:v:0]split=").append(variants.size());
        for (int i = 0; i < variants.size(); i++) g.append("[s").append(i).append(']');
        for (int i = 0; i < variants.size(); i++) {
            Variant v = variants.get(i);
            g.append(";[s").append(i).append("]scale=").append(v.width()).append(':').append(v.height())
                    .append(":flags=bicubic,setsar=1[v").append(i).append(']');
        }
        return g.toString();
    }

    static String varStreamMap(List<Variant> variants, boolean audio) {
        List<String> parts = new ArrayList<>();
        for (int i = 0; i < variants.size(); i++) {
            parts.add("v:" + i + (audio ? ",a:" + i : "") + ",name:" + variants.get(i).name());
        }
        return String.join(" ", parts);
    }

    public static List<String> thumbnail(TranscoderProperties.Ffmpeg cfg, Path source, Path output, double durationSec) {
        double at = Math.min(5.0, Math.max(0.0, durationSec * 0.2));
        return List.of(cfg.ffmpegPath(), "-hide_banner", "-nostdin", "-y", "-loglevel", "error",
                "-ss", String.format(java.util.Locale.ROOT, "%.2f", at), "-i", source.toString(),
                "-frames:v", "1", "-vf", "scale='min(640,iw)':-2", "-q:v", "3", output.toString());
    }
}
