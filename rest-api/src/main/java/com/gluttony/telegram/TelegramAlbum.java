package com.gluttony.telegram;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.TimeUnit;
import java.util.zip.ZipFile;

final class TelegramAlbum {
    interface Sender {
        void send(List<Path> files, boolean first) throws IOException;
    }

    static void deliver(Path archive, String ffmpeg, Sender sender) throws IOException {
        try (var zip = new ZipFile(archive.toFile())) {
            if (zip.size() == 0) throw new IOException("Empty album");
            var entries = zip.entries();
            for (int left = zip.size(); left > 0;) {
                int count = left == 11 ? 9 : Math.min(left, 10);
                var files = new ArrayList<Path>();
                var temporary = new ArrayList<Path>();
                try {
                    for (int i = 0; i < count; i++) {
                        var entry = entries.nextElement();
                        String name = entry.getName();
                        if (!name.matches("[0-9]+-(photo[.](jpg|png|webp)|(video|animation)[.]mp4)"))
                            throw new IOException("Unexpected attachment");
                        boolean video = name.endsWith(".mp4");
                        if (entry.getSize() <= 0 || entry.getSize() > (video ? 500L * 1024 * 1024 : 50_000_000L))
                            throw new IOException("Invalid attachment size");
                        Path file = Files.createTempFile(archive.getParent(), "tg-", name.endsWith("-animation.mp4") ? "-animation.mp4" : name.substring(name.lastIndexOf('.')));
                        temporary.add(file);
                        try (var in = zip.getInputStream(entry); var out = Files.newOutputStream(file)) {
                            in.transferTo(out);
                        }
                        if (video) {
                            file = TelegramVideo.prepare(ffmpeg, file);
                            temporary.add(file);
                        } else if (name.endsWith(".webp") || Files.size(file) > 10_000_000L) {
                            Path jpeg = Files.createTempFile(archive.getParent(), "tg-", ".jpg");
                            temporary.add(jpeg);
                            convert(ffmpeg, file, jpeg);
                            file = jpeg;
                        }
                        files.add(file);
                    }
                    sender.send(files, left == zip.size());
                } finally {
                    for (Path file : temporary) Files.deleteIfExists(file);
                }
                left -= count;
            }
        }
    }

    private static void convert(String ffmpeg, Path input, Path jpeg) throws IOException {
        var process = new ProcessBuilder(ffmpeg, "-nostdin", "-v", "error", "-y", "-protocol_whitelist",
                "file", "-threads", "1", "-i", input.toString(), "-frames:v", "1", "-vf",
                "scale=min(2560\\,iw):min(2560\\,ih):force_original_aspect_ratio=decrease",
                "-q:v", "3", jpeg.toString()).redirectError(ProcessBuilder.Redirect.DISCARD).start();
        try {
            if (!process.waitFor(30, TimeUnit.SECONDS) || process.exitValue() != 0
                    || Files.size(jpeg) == 0 || Files.size(jpeg) > 10_000_000L)
                throw new IOException("Photo conversion failed");
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new IOException(e);
        } finally {
            if (process.isAlive()) process.destroyForcibly();
        }
    }
}
