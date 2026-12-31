package com.gluttony.processing;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.concurrent.TimeUnit;

public record Mp3Encoder(String executable) {
    private Path thumbnail(Path dir, Path source) throws InterruptedException {
        Path jpeg = dir.resolve("cover.jpg");
        var candidates = new java.util.ArrayList<Path>();
        try (var files = Files.list(dir)) {
            files.filter(path -> path.getFileName().toString().matches("(?i)artwork(?:[.][a-z0-9_-]+)*[.](jpg|jpeg|png|webp|avif|gif|jfif)"))
                    .sorted().limit(3).forEach(candidates::add);
        } catch (IOException ignored) { /* Try the source's embedded artwork. */ }
        candidates.add(source);
        for (Path image : candidates) {
            if (!Files.isRegularFile(image)) continue;
            try {
                if (!image.equals(source) && Files.size(image) > 10_000_000) continue;
                Process process = new ProcessBuilder(executable, "-nostdin", "-v", "error", "-y",
                        "-protocol_whitelist", "file", "-threads", "1", "-i", image.toAbsolutePath().toString(),
                        "-map", image.equals(source) ? "0:v:disp:attached_pic" : "0:v:0",
                        "-frames:v", "1", "-vf", "scale=320:320:force_original_aspect_ratio=decrease",
                        "-q:v", "3", jpeg.toAbsolutePath().toString())
                        .redirectError(ProcessBuilder.Redirect.DISCARD).start();
                try {
                    if (process.waitFor(15, TimeUnit.SECONDS) && process.exitValue() == 0
                            && Files.size(jpeg) > 0 && Files.size(jpeg) < 200000) return jpeg;
                } finally {
                    if (process.isAlive()) process.destroyForcibly().waitFor();
                }
                Files.deleteIfExists(jpeg);
            } catch (IOException ignored) {
                // Optional artwork must not prevent audio delivery.
            }
        }
        return null;
    }

    public Path encode(Path source, Path workDir) throws IOException, InterruptedException {
        Path cover = thumbnail(workDir, source);
        if (likelyMp3(source)) {
            try { return write(source, workDir, cover, true); }
            catch (IOException failed) { Files.deleteIfExists(workDir.resolve("audio-copy.mp3")); }
        }
        return write(source, workDir, cover, false);
    }

    private boolean likelyMp3(Path source) throws IOException {
        try (var in = Files.newInputStream(source)) {
            int a = in.read(), b = in.read();
            return (a == 'I' && b == 'D' && in.read() == '3') || (a == 255 && (b & 230) == 226);
        }
    }

    private Path write(Path source, Path workDir, Path cover, boolean copy) throws IOException, InterruptedException {
        Path output = workDir.resolve(copy ? "audio-copy.mp3" : "audio.mp3");
        var builder = new ProcessBuilder(executable, "-nostdin", "-v", "error", "-n",
                "-protocol_whitelist", "file", "-i", source.toAbsolutePath().toString());
        if (cover != null) builder.command().addAll(java.util.List.of("-protocol_whitelist", "file", "-i",
                cover.toAbsolutePath().toString()));
        builder.command().addAll(java.util.List.of("-map", "0:a:0", "-id3v2_version", "3", "-c:a"));
        builder.command().addAll(copy ? java.util.List.of("copy") : java.util.List.of("libmp3lame", "-q:a", "2"));
        if (cover != null) builder.command().addAll(java.util.List.of("-map", "1:v:0", "-c:v", "copy",
                "-disposition:v", "attached_pic", "-metadata:s:v", "title=Album cover",
                "-metadata:s:v", "comment=Cover (front)"));
        var tags = AudioTags.read(workDir);
        if (!tags.title().isBlank()) builder.command().addAll(java.util.List.of("-metadata", "title=" + tags.title()));
        if (!tags.artist().isBlank()) builder.command().addAll(java.util.List.of("-metadata", "artist=" + tags.artist()));
        builder.command().add(output.toAbsolutePath().toString());
        Process process = builder
                .redirectOutput(ProcessBuilder.Redirect.DISCARD)
                .redirectError(ProcessBuilder.Redirect.DISCARD).start();
        try {
            if (!process.waitFor(10, TimeUnit.MINUTES)) {
                throw new IOException("FFmpeg timed out");
            }
            if (process.exitValue() != 0 || Files.size(output) == 0) {
                throw new IOException("MP3 encoding failed");
            }
            System.getLogger(Mp3Encoder.class.getName()).log(System.Logger.Level.INFO,
                    "MP3 job=" + workDir.getFileName() + " audio=" + (copy ? "copy" : "encode") + " artwork=" + (cover == null ? "missing" : "embedded"));
            return copy ? Files.move(output, workDir.resolve("audio.mp3")) : output;
        } finally {
            if (process.isAlive()) {
                process.destroyForcibly().waitFor();
            }
        }
    }
}
