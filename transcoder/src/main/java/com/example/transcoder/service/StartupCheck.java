package com.example.transcoder.service;

import com.example.transcoder.config.TranscoderProperties;
import java.io.IOException;
import java.util.concurrent.TimeUnit;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.boot.ApplicationArguments;
import org.springframework.boot.ApplicationRunner;
import org.springframework.stereotype.Component;

/** Fail fast (container restarts, error is visible) if FFmpeg is missing. */
@Component
public class StartupCheck implements ApplicationRunner {

    private static final Logger log = LoggerFactory.getLogger(StartupCheck.class);
    private final TranscoderProperties props;

    public StartupCheck(TranscoderProperties props) {
        this.props = props;
    }

    @Override
    public void run(ApplicationArguments args) throws Exception {
        for (String bin : new String[] {props.ffmpeg().ffmpegPath(), props.ffmpeg().ffprobePath()}) {
            try {
                Process p = new ProcessBuilder(bin, "-version").redirectErrorStream(true).start();
                String firstLine = new String(p.getInputStream().readAllBytes()).lines().findFirst().orElse("?");
                if (!p.waitFor(10, TimeUnit.SECONDS) || p.exitValue() != 0) {
                    throw new IllegalStateException(bin + " -version failed");
                }
                log.info("{}", firstLine);
            } catch (IOException e) {
                throw new IllegalStateException("Required binary not found: " + bin, e);
            }
        }
    }
}
