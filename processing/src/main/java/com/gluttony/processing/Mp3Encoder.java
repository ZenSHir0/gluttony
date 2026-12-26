package com.gluttony.processing;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.concurrent.TimeUnit;

public record Mp3Encoder(String executable) {
    private Path thumbnail(Path dir) throws InterruptedException {
        Path jpeg = dir.resolve("cover.jpg");
        for (String extension : java.util.List.of("jpg", "jpeg", "png", "webp")) {
            Path image = dir.resolve("artwork." + extension);
            if (!Files.isRegularFile(image)) continue;
            try {
                if (Files.size(image) > 10_000_000) continue;
                Process process = new ProcessBuilder(executable, "-nostdin", "-v", "error", "-y",
                        "-protocol_whitelist", "file", "-threads", "1", "-i", image.toAbsolutePath().toString(),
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
        Path output = workDir.resolve("audio.mp3");
        var builder = new ProcessBuilder(executable, "-nostdin", "-v", "error", "-n",
                "-protocol_whitelist", "file", "-i", source.toAbsolutePath().toString());
        Path cover = thumbnail(workDir);
        if (cover != null) builder.command().addAll(java.util.List.of("-protocol_whitelist", "file", "-i",
                cover.toAbsolutePath().toString(), "-map", "1:v:0", "-c:v", "copy", "-disposition:v", "attached_pic",
                "-metadata:s:v", "comment=Cover (front)"));
        builder.command().addAll(java.util.List.of("-map", "0:a:0", "-c:a", "libmp3lame", "-q:a", "2", "-id3v2_version", "3"));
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
            return output;
        } finally {
            if (process.isAlive()) {
                process.destroyForcibly().waitFor();
            }
        }
    }
}
