package com.gluttony.media;

import com.gluttony.core.ExtractionException;
import java.io.*;
import java.net.*;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.zip.ZipEntry;
import java.util.zip.ZipOutputStream;

import static com.gluttony.core.ExtractionException.Reason.*;

public record MediaFiles(Transport transport) {
    private static final long LIMIT = 500L * 1024 * 1024;

    @FunctionalInterface
    public interface Transport {
        InputStream open(URI uri) throws IOException;
    }

    public static Transport http() {
        return uri -> {
            var connection = (HttpURLConnection) uri.toURL().openConnection();
            connection.setInstanceFollowRedirects(false);
            connection.setConnectTimeout(10_000);
            connection.setReadTimeout(30_000);
            connection.setRequestProperty("User-Agent", "Gluttony/0.1");
            int status = connection.getResponseCode();
            if (status != 200) {
                connection.disconnect();
                throw new IOException("HTTP " + status + " from " + uri.getHost());
            }
            return connection.getInputStream();
        };
    }

    public record Attachment(URI url, boolean photo, boolean animation) {
        public Attachment(URI url, boolean photo) { this(url, photo, false); }
        String extension(byte[] header) throws ExtractionException {
            if (header.length == 12) {
                if (!photo && new String(header, 4, 4, java.nio.charset.StandardCharsets.US_ASCII).equals("ftyp")) return "mp4";
                if (photo && header[0] == -1 && header[1] == -40 && header[2] == -1) return "jpg";
                if (photo && header[0] == -119 && header[1] == 80 && header[2] == 78 && header[3] == 71) return "png";
                if (photo && new String(header, java.nio.charset.StandardCharsets.US_ASCII).matches("(?s)RIFF....WEBP")) return "webp";
            }
            throw new ExtractionException(DOWNLOAD_FAILED);
        }
    }

    public Path download(List<Attachment> items, Path dir, boolean singleVideo) throws IOException, InterruptedException {
        return download(items, dir, singleVideo, LIMIT);
    }

    public Path download(List<Attachment> items, Path dir, boolean singleVideo, long budget)
            throws IOException, InterruptedException {
        if (budget <= 0) throw new ExtractionException(TOO_LARGE);
        if (items.isEmpty()) throw new ExtractionException(NO_MEDIA);
        if (singleVideo && (items.size() != 1 || items.getFirst().photo)) throw new ExtractionException(INVALID_TRACK);
        Path file = dir.resolve(!singleVideo ? "attachments.zip" : items.getFirst().animation ? "animation.mp4" : "video.mp4");
        long remaining = Math.min(LIMIT, budget);
        byte[] buffer = new byte[65536];
        long deadline = System.nanoTime() + java.time.Duration.ofMinutes(5).toNanos();
        try (var out = new BufferedOutputStream(Files.newOutputStream(file));
             var zip = singleVideo ? null : new ZipOutputStream(out)) {
            if (zip != null) zip.setLevel(0);
            int index = 0;
            for (var item : items) {
                try (var in = new BufferedInputStream(transport.open(item.url))) {
                    in.mark(12);
                    String extension = item.extension(in.readNBytes(12));
                    in.reset();
                    String name = "%02d-%s.%s".formatted(++index, item.photo ? "photo" : item.animation ? "animation" : "video", extension);
                    if (zip != null) zip.putNextEntry(new ZipEntry(name));
                    for (int n; (n = in.read(buffer)) != -1;) {
                        if (Thread.interrupted()) throw new InterruptedException();
                        if (System.nanoTime() > deadline) throw new ExtractionException(TIMEOUT);
                        if ((remaining -= n) < 0) throw new ExtractionException(TOO_LARGE);
                        (singleVideo ? out : zip).write(buffer, 0, n);
                    }
                    if (zip != null) zip.closeEntry();
                }
            }
        } catch (IOException | InterruptedException e) {
            Files.deleteIfExists(file);
            if (e instanceof InterruptedException || e instanceof ExtractionException) throw e;
            throw new ExtractionException(e instanceof SocketTimeoutException ? TIMEOUT : DOWNLOAD_FAILED, e);
        }
        return file;
    }
}
