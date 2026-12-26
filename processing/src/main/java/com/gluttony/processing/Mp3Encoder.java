package com.gluttony.processing;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.concurrent.TimeUnit;

public record Mp3Encoder(String executable) {
    public Path encode(Path source, Path workDir) throws IOException, InterruptedException {
        Path output = workDir.resolve("audio.mp3");
        var builder = new ProcessBuilder(executable, "-nostdin", "-v", "error", "-n",
                "-protocol_whitelist", "file", "-i", source.toAbsolutePath().toString(),
                "-map", "0:a:0", "-c:a", "libmp3lame", "-q:a", "2", "-id3v2_version", "3");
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
