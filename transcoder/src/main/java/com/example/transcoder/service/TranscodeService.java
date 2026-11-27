package com.example.transcoder.service;

import com.example.transcoder.config.TranscoderProperties;
import com.example.transcoder.ffmpeg.FfmpegCommandBuilder;
import com.example.transcoder.ffmpeg.FfmpegException;
import com.example.transcoder.ffmpeg.FfmpegRunner;
import com.example.transcoder.ffmpeg.LadderPlanner;
import com.example.transcoder.ffmpeg.MasterPlaylistParser;
import com.example.transcoder.ffmpeg.MediaInfo;
import com.example.transcoder.ffmpeg.MediaProbe;
import com.example.transcoder.ffmpeg.PermanentFailureException;
import com.example.transcoder.ffmpeg.Variant;
import com.example.transcoder.queue.ClaimedJob;
import com.example.transcoder.queue.JobQueue;
import com.example.transcoder.queue.JobResult;
import com.example.transcoder.storage.ObjectStore;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Comparator;
import java.util.List;
import java.util.Locale;
import java.util.stream.Stream;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Service;
import software.amazon.awssdk.services.s3.model.S3Exception;

/** The whole pipeline for one job: download -> probe -> FFmpeg -> thumbnail -> upload -> mark READY. */
@Service
public class TranscodeService {

    private static final Logger log = LoggerFactory.getLogger(TranscodeService.class);

    // progress budget: 0-2 download+probe, 2-90 ffmpeg, 90-99 upload, 100 = READY
    private static final int PCT_ENCODE_START = 2;
    private static final int PCT_ENCODE_SPAN = 88;
    private static final int PCT_UPLOAD_START = 90;
    private static final int PCT_UPLOAD_SPAN = 9;

    private final TranscoderProperties props;
    private final JdbcClient jdbc;
    private final ObjectStore store;
    private final MediaProbe probe;
    private final FfmpegRunner runner;
    private final JobQueue queue;

    public TranscodeService(TranscoderProperties props, JdbcClient jdbc, ObjectStore store, MediaProbe probe,
                            FfmpegRunner runner, JobQueue queue) {
        this.props = props;
        this.jdbc = jdbc;
        this.store = store;
        this.probe = probe;
        this.runner = runner;
        this.queue = queue;
    }

    public void process(ClaimedJob job, RunContext ctx) throws Exception {
        String label = "job-" + job.jobId() + "/" + job.videoId().toString().substring(0, 8);
        Path dir = props.workDir().resolve(job.videoId() + "-a" + job.attempt());
        deleteRecursively(dir);
        Files.createDirectories(dir);
        try {
            String rawKey = jdbc.sql("SELECT raw_key FROM video WHERE id = :id").param("id", job.videoId())
                    .query(String.class).optional()
                    .orElseThrow(() -> new PermanentFailureException("Video row no longer exists"));

            Path source = dir.resolve("source.bin");
            log.info("[{}] attempt {}/{}: downloading {}/{}", label, job.attempt(), props.maxAttempts(),
                    props.s3().rawBucket(), rawKey);
            try {
                store.download(props.s3().rawBucket(), rawKey, source);
            } catch (S3Exception e) {
                if (e.statusCode() == 404) {
                    throw new PermanentFailureException("The raw upload " + rawKey + " no longer exists in storage");
                }
                throw e;
            }
            ensureRunning(ctx);

            MediaInfo info = probe.probe(source);
            List<Variant> variants = LadderPlanner.plan(info, props.ladder());
            log.info("[{}] source {}x{} {}s fps={} audio={} -> renditions {}", label, info.width(), info.height(),
                    String.format(Locale.ROOT, "%.1f", info.durationSec()), info.fps(), info.hasAudio(),
                    variants.stream().map(Variant::name).toList());
            ctx.progress(PCT_ENCODE_START);

            Path out = dir.resolve("out");
            for (Variant v : variants) {
                Files.createDirectories(out.resolve(v.name()));
            }
            int threads = Math.max(1, Runtime.getRuntime().availableProcessors() / props.effectiveConcurrency());
            runner.run(label, FfmpegCommandBuilder.hls(props.ffmpeg(), source, out, info, variants, threads), dir,
                    info.durationSec(),
                    pct -> ctx.progress(PCT_ENCODE_START + pct * PCT_ENCODE_SPAN / 100), ctx::cancelled);
            runner.run(label + "/thumb", FfmpegCommandBuilder.thumbnail(props.ffmpeg(), source,
                    out.resolve("thumbnail.jpg"), info.durationSec()), dir, info.durationSec(), p -> { }, ctx::cancelled);

            Path master = out.resolve("master.m3u8");
            if (!Files.exists(master)) {
                throw new FfmpegException("ffmpeg finished but produced no master.m3u8", 0);
            }
            List<MasterPlaylistParser.ParsedRendition> renditions =
                    MasterPlaylistParser.parse(Files.readString(master, StandardCharsets.UTF_8));
            if (renditions.isEmpty()) {
                throw new FfmpegException("master.m3u8 lists no renditions", 0);
            }

            // Idempotent: wipe ONLY this job's own version path, then (re)write it.
            String prefix = job.videoId() + "/" + props.outputVersion() + "/";
            store.deletePrefix(props.s3().hlsBucket(), prefix);
            uploadTree(label, out, prefix, ctx);
            ensureRunning(ctx);

            JobResult result = new JobResult(info.durationSec(), info.width(), info.height(), prefix,
                    renditions.stream().map(r -> new JobResult.RenditionRow(r.name(), r.resolution(), r.bandwidth())).toList());
            queue.complete(job, result);
            log.info("[{}] READY with renditions {}", label, renditions);
        } finally {
            deleteRecursively(dir);
        }
    }

    private void uploadTree(String label, Path out, String prefix, RunContext ctx) throws IOException {
        List<Path> files;
        try (Stream<Path> s = Files.walk(out)) {
            files = s.filter(Files::isRegularFile).sorted().toList();
        }
        // playlists last: a playlist never becomes visible before the segments it references
        List<Path> ordered = Stream.concat(
                files.stream().filter(f -> !f.getFileName().toString().endsWith(".m3u8")),
                files.stream().filter(f -> f.getFileName().toString().endsWith(".m3u8"))).toList();
        int done = 0;
        for (Path file : ordered) {
            ensureRunning(ctx);
            String key = prefix + out.relativize(file).toString().replace('\\', '/');
            store.upload(props.s3().hlsBucket(), key, file, contentType(file));
            done++;
            ctx.progress(PCT_UPLOAD_START + done * PCT_UPLOAD_SPAN / ordered.size());
        }
        log.info("[{}] uploaded {} objects under {}/{}", label, ordered.size(), props.s3().hlsBucket(), prefix);
    }

    private static void ensureRunning(RunContext ctx) {
        if (ctx.cancelled()) {
            throw new FfmpegRunner.CancelledException();
        }
    }

    static String contentType(Path file) {
        String n = file.getFileName().toString().toLowerCase(Locale.ROOT);
        if (n.endsWith(".m3u8")) return "application/vnd.apple.mpegurl";
        if (n.endsWith(".m4s")) return "video/iso.segment";
        if (n.endsWith(".mp4")) return "video/mp4";
        if (n.endsWith(".jpg") || n.endsWith(".jpeg")) return "image/jpeg";
        return "application/octet-stream";
    }

    private static void deleteRecursively(Path dir) {
        if (!Files.exists(dir)) return;
        try (Stream<Path> s = Files.walk(dir)) {
            s.sorted(Comparator.reverseOrder()).forEach(p -> {
                try {
                    Files.deleteIfExists(p);
                } catch (IOException e) {
                    log.warn("Could not delete {}: {}", p, e.toString());
                }
            });
        } catch (IOException e) {
            log.warn("Could not clean {}: {}", dir, e.toString());
        }
    }
}
