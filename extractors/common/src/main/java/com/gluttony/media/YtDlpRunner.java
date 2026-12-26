package com.gluttony.media;

import com.gluttony.core.ExtractionException;
import com.gluttony.core.ExtractionException.Reason;

import java.io.IOException;
import java.nio.file.Path;
import java.util.List;
import java.util.concurrent.TimeUnit;

@FunctionalInterface
public interface YtDlpRunner {
    void run(Path directory, List<String> args, Reason failure) throws IOException, InterruptedException;

    static YtDlpRunner process(String executable) {
        return (directory, args, failure) -> {
            var builder = new ProcessBuilder(executable, "--ignore-config", "--no-playlist",
                    "--playlist-end", "2", "--no-warnings", "--socket-timeout", "15", "--retries", "2");
            String proxyHost = System.getProperty("https.proxyHost", "");
            if (!proxyHost.isBlank()) {
                String proxyPort = System.getProperty("https.proxyPort", "443");
                builder.command().addAll(List.of("--proxy", "http://" + proxyHost + ":" + proxyPort));
            }
            builder.command().addAll(args);
            builder.directory(directory.toFile()).redirectError(ProcessBuilder.Redirect.DISCARD);
            if (failure == Reason.LOOKUP_FAILED) {
                builder.redirectOutput(directory.resolve("track.txt").toFile());
            } else {
                builder.redirectOutput(ProcessBuilder.Redirect.DISCARD);
            }
            Process process;
            try {
                process = builder.start();
            } catch (IOException e) {
                throw new ExtractionException(failure, e);
            }
            try {
                if (!process.waitFor(failure == Reason.LOOKUP_FAILED ? 45 : 300, TimeUnit.SECONDS)) {
                    throw new ExtractionException(Reason.TIMEOUT);
                }
                if (process.exitValue() != 0) throw new ExtractionException(failure);
            } finally {
                if (process.isAlive()) {
                    process.descendants().forEach(ProcessHandle::destroyForcibly);
                    process.destroyForcibly().waitFor();
                }
            }
        };
    }
}
