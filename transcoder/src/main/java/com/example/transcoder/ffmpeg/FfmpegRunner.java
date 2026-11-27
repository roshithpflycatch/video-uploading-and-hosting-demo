package com.example.transcoder.ffmpeg;

import java.io.BufferedReader;
import java.io.IOException;
import java.io.InputStreamReader;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.util.ArrayDeque;
import java.util.Deque;
import java.util.List;
import java.util.OptionalLong;
import java.util.concurrent.TimeUnit;
import java.util.function.BooleanSupplier;
import java.util.function.IntConsumer;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Component;

/** Runs ffmpeg via {@link ProcessBuilder}, streaming progress and honouring cancellation. */
@Component
public class FfmpegRunner {

    private static final Logger log = LoggerFactory.getLogger(FfmpegRunner.class);

    /** Thrown when {@code cancelled} turned true and the process was killed. */
    public static class CancelledException extends RuntimeException {
        public CancelledException() {
            super("ffmpeg cancelled");
        }
    }

    public void run(String label, List<String> command, Path workDir, double durationSec, IntConsumer onProgress,
                    BooleanSupplier cancelled) throws IOException, InterruptedException {
        log.info("[{}] starting: {}", label, String.join(" ", command));
        Process process = new ProcessBuilder(command).directory(workDir.toFile()).start();
        process.getOutputStream().close();

        Deque<String> stderrTail = new ArrayDeque<>();
        Thread err = Thread.ofVirtual().name("ffmpeg-stderr-" + label).start(() -> drainStderr(process, stderrTail));
        Thread out = Thread.ofVirtual().name("ffmpeg-progress-" + label)
                .start(() -> readProgress(label, process, durationSec, onProgress));

        try {
            while (!process.waitFor(500, TimeUnit.MILLISECONDS)) {
                if (cancelled.getAsBoolean()) {
                    kill(process);
                    throw new CancelledException();
                }
            }
        } catch (InterruptedException e) {
            kill(process);
            throw e;
        }
        out.join(2000);
        err.join(2000);

        int exit = process.exitValue();
        if (exit != 0) {
            String tail;
            synchronized (stderrTail) {
                tail = String.join("\n", stderrTail);
            }
            throw new FfmpegException("ffmpeg exited with code " + exit + ":\n" + tail, exit);
        }
        log.info("[{}] finished OK", label);
    }

    private static void kill(Process process) throws InterruptedException {
        process.destroy();
        if (!process.waitFor(5, TimeUnit.SECONDS)) {
            process.destroyForcibly();
            process.waitFor(5, TimeUnit.SECONDS);
        }
    }

    private static void readProgress(String label, Process process, double durationSec, IntConsumer onProgress) {
        int lastLogged = -1;
        try (BufferedReader r = new BufferedReader(new InputStreamReader(process.getInputStream(), StandardCharsets.UTF_8))) {
            String line;
            while ((line = r.readLine()) != null) {
                OptionalLong micros = ProgressParser.outTimeMicros(line);
                if (micros.isPresent()) {
                    int pct = ProgressParser.percent(micros.getAsLong(), durationSec);
                    onProgress.accept(pct);
                    if (pct / 10 > lastLogged / 10 || lastLogged < 0) {
                        lastLogged = pct;
                        log.info("[{}] ffmpeg progress {}%", label, pct);
                    }
                }
            }
        } catch (IOException ignored) {
            // process ended
        }
    }

    private static void drainStderr(Process process, Deque<String> tail) {
        try (BufferedReader r = new BufferedReader(new InputStreamReader(process.getErrorStream(), StandardCharsets.UTF_8))) {
            String line;
            while ((line = r.readLine()) != null) {
                log.debug("ffmpeg: {}", line);
                synchronized (tail) {
                    tail.addLast(line);
                    if (tail.size() > 40) tail.removeFirst();
                }
            }
        } catch (IOException ignored) {
            // process ended
        }
    }
}
