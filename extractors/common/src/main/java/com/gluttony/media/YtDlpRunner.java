package com.gluttony.media;

import com.gluttony.core.ExtractionException;
import com.gluttony.core.ExtractionException.Reason;

import java.io.IOException;
import java.nio.file.Files;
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
            if (failure == Reason.LOOKUP_FAILED && args.contains("--flat-playlist")
                    && args.getLast().startsWith("scsearch")) {
                var plugins = Path.of(System.getProperty("gluttony.searchPlugins",
                        Path.of(executable).toAbsolutePath().resolveSibling("plugins").toString()));
                builder.command().add("--no-plugin-dirs");
                if (Files.isRegularFile(plugins.resolve("metadata/yt_dlp_plugins/extractor/metadata.py")))
                    builder.command().addAll(List.of("--plugin-dirs", plugins.toAbsolutePath().toString()));
            }
            String proxyHost = System.getProperty("https.proxyHost", "");
            if (!proxyHost.isBlank()) {
                String proxyPort = System.getProperty("https.proxyPort", "443");
                builder.command().addAll(List.of("--proxy", "http://" + proxyHost + ":" + proxyPort));
            }
            builder.command().addAll(args);
            builder.directory(directory.toFile());
            if (failure == Reason.LOOKUP_FAILED) {
                builder.redirectOutput(directory.resolve("track.txt").toFile());
            } else {
                builder.redirectOutput(ProcessBuilder.Redirect.DISCARD);
            }
            String stage = failure == Reason.LOOKUP_FAILED ? "lookup" : "download";
            if (args.contains("matched.txt")) stage = "single-pass";
            long started = System.nanoTime();
            Process process;
            try {
                process = builder.start();
            } catch (IOException e) {
                throw failed(failure, stage, "not-started", "START_FAILED", e);
            }
            System.getLogger(YtDlpRunner.class.getName()).log(System.Logger.Level.INFO,
                    "timing job=" + directory.getFileName() + " stage=" + stage
                    + " spawnMs=" + (System.nanoTime() - started) / 1_000_000);
            var diagnostics = new YtDlpDiagnostics();
            Thread reader = Thread.ofPlatform().daemon().name("yt-dlp-stderr").start(() -> diagnostics.drain(process.getErrorStream()));
            try {
                if (!waitForExit(process, directory, args.contains("--check-formats"), failure == Reason.LOOKUP_FAILED ? 45 : 300)) {
                    throw failed(Reason.TIMEOUT, stage, "timeout", "TIME_LIMIT", null);
                }
                if (process.exitValue() != 0) {
                    reader.join(2000);
                    String reason = reader.isAlive() ? "STDERR_PENDING" : diagnostics.reason();
                    if (args.contains("--check-formats")) {
                        stage = Files.exists(directory.resolve("matched.txt")) ? "media-transfer"
                                : Files.exists(directory.resolve("resolved.txt")) ? "format-selection" : "metadata";
                    }
                    throw failed(failure, stage, Integer.toString(process.exitValue()), reason, null);
                }
            } finally {
                if (process.isAlive()) {
                    process.descendants().forEach(ProcessHandle::destroyForcibly);
                    process.destroyForcibly().waitFor();
                }
                if (args.contains("--check-formats")) logFormat(directory);
            }
        };
    }

    private static boolean waitForExit(Process process, Path directory, boolean youtubeVideo, int seconds)
            throws InterruptedException, IOException {
        if (!youtubeVideo) return process.waitFor(seconds, TimeUnit.SECONDS);
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(seconds);
        while (!process.waitFor(1, TimeUnit.SECONDS)) {
            if (System.nanoTime() >= deadline) return false;
            // Count separate streams only, not FFmpeg's second copy during merging.
            var sizes = new java.util.HashMap<String, Long>();
            try (var files = Files.newDirectoryStream(directory, "video.f*")) {
                for (Path path : files) {
                    String name = path.getFileName().toString().replaceFirst("[.]part$", "");
                    if (!name.matches("video[.]f[0-9-]+[.](mp4|m4a)")) continue;
                    try {
                        sizes.merge(name, Files.size(path), Math::max);
                    } catch (java.nio.file.NoSuchFileException renamed) {
                        // yt-dlp renames .part files as streams finish.
                    }
                }
            }
            long streams = sizes.values().stream().mapToLong(Long::longValue).sum();
            if (streams > 500L * 1024 * 1024)
                throw new ExtractionException(Reason.TOO_LARGE, null, "stage=streams bytes=" + streams);
        }
        return true;
    }

    private static void logFormat(Path directory) {
        try (var stream = Files.newInputStream(directory.resolve("selected.txt"))) {
            String format = new String(stream.readNBytes(64), java.nio.charset.StandardCharsets.US_ASCII).strip();
            String details = "";
            try (var estimates = Files.newInputStream(directory.resolve("estimate.txt"))) {
                String[] fields = new String(estimates.readNBytes(96), java.nio.charset.StandardCharsets.US_ASCII).strip().split(" ");
                if (fields.length == 3 && java.util.Arrays.stream(fields).allMatch(f -> f.matches("NA|[0-9.]+")))
                    details = " height=" + fields[0] + " fps=" + fields[1] + " estimatedBytes=" + fields[2];
            } catch (IOException ignored) {
                // Optional format details.
            }
            if (format.matches("[0-9]{1,6}([+][0-9]{1,6})?"))
                System.getLogger(YtDlpRunner.class.getName()).log(System.Logger.Level.INFO,
                        "timing job=" + directory.getFileName() + " selectedFormat=" + format + details);
        } catch (IOException ignored) {
            // No selected format if the request failed before before_dl.
        }
    }

    private static ExtractionException failed(Reason failure, String stage, String exit, String reason, IOException cause) {
        String detail = "yt-dlp failed stage=" + stage + " exit=" + exit + " reason=" + reason;
        return new ExtractionException(failure, cause, detail);
    }
}
