package com.gluttony;

import com.gluttony.jobs.Jobs;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.http.HttpRange;
import org.springframework.web.bind.annotation.*;
import org.springframework.web.server.ResponseStatusException;

import java.io.IOException;
import java.net.URI;
import java.nio.ByteBuffer;
import java.nio.channels.FileChannel;
import java.time.Instant;
import java.util.NoSuchElementException;
import java.util.UUID;

import static org.springframework.http.HttpStatus.*;

@RestController
public class PublicDownloads {
    public record Download(String url, Instant expiresAt) {}
    private final java.util.concurrent.Semaphore transfers = new java.util.concurrent.Semaphore(4);
    private final Jobs jobs;
    private final String origin;

    public PublicDownloads(Jobs jobs, @Value("${gluttony.publicorigin:}") String origin) {
        this.jobs = jobs;
        this.origin = origin.strip().replaceFirst("/$", "");
        if (enabled()) {
            URI uri = URI.create(this.origin);
            if (!"https".equals(uri.getScheme()) || uri.getHost() == null || uri.getUserInfo() != null
                    || !uri.getPath().isEmpty() || uri.getQuery() != null || uri.getFragment() != null) {
                throw new IllegalArgumentException("Expected HTTPS origin");
            }
        }
    }

    public boolean enabled() { return !origin.isEmpty(); }

    @PostMapping("/api/v1/jobs/{id}/link")
    public Download issue(@PathVariable("id") UUID id) {
        if (!enabled()) throw new ResponseStatusException(NOT_FOUND);
        try {
            var link = jobs.link(id);
            return new Download(origin + "/d/" + link.token(), link.expiresAt());
        } catch (IllegalStateException e) {
            throw new ResponseStatusException(CONFLICT);
        }
    }

    @ExceptionHandler(NoSuchElementException.class)
    @ResponseStatus(NOT_FOUND)
    void missing() {}

    private static final String LINK = "/d/{token:[A-Za-z0-9_-]{43}}";

    @GetMapping(value = LINK + "/watch", produces = "text/html;charset=UTF-8")
    String watch(@PathVariable("token") String token, HttpServletResponse response) {
        headers(response);
        var id = jobs.resolveLink(token);
        if (jobs.status(id).format() != com.gluttony.core.Format.MP4) throw new NoSuchElementException();
        response.setHeader("Content-Security-Policy", "default-src 'none'; media-src 'self'; style-src 'unsafe-inline'; base-uri 'none'");
        return """
                <!doctype html><html lang="ru"><head><meta charset="utf-8">
                <meta name="viewport" content="width=device-width, initial-scale=1">
                <title>Gluttony · Видео</title>
                <meta property="og:title" content="Gluttony · Видео">
                <meta property="og:type" content="video.other">
                <meta property="og:url" content="$BASE/watch">
                <meta property="og:video" content="$BASE/video.mp4">
                <meta property="og:video:secure_url" content="$BASE/video.mp4">
                <meta property="og:video:type" content="video/mp4">
                <style>
                body{margin:0;background:#101114;color:white;font:16px system-ui;display:grid;min-height:100dvh;place-content:center;gap:16px}
                video{width:100vw;max-height:80dvh;background:black}
                a{justify-self:center;padding:12px 24px;border-radius:20px;background:#224c82;color:white;text-decoration:none}
                </style></head><body>
                <video controls playsinline preload="metadata" src="$BASE/video.mp4"></video>
                <a href="$BASE">Скачать MP4</a></body></html>
                """.replace("$BASE", org.springframework.web.util.HtmlUtils.htmlEscape(origin + "/d/" + token));
    }

    @GetMapping({LINK, LINK + "/video.mp4"})
    void download(@PathVariable("token") String token, HttpServletRequest request,
                  HttpServletResponse response) throws IOException {
        headers(response);
        UUID id = jobs.resolveLink(token);
        if (!transfers.tryAcquire()) {
            response.setHeader("Retry-After", "5");
            response.setStatus(429);
            return;
        }
        try {
            transfer(id, request, response);
        } finally {
            transfers.release();
        }
    }

    private void headers(HttpServletResponse response) {
        response.setHeader("X-Robots-Tag", "noindex, nofollow");
        response.setHeader("Cache-Control", "private, no-store");
        response.setHeader("Referrer-Policy", "no-referrer");
        response.setHeader("X-Content-Type-Options", "nosniff");
        if (!enabled()) throw new NoSuchElementException();
    }

    private void transfer(UUID id, HttpServletRequest request, HttpServletResponse response) throws IOException {
        var format = jobs.status(id).format();
        boolean inline = request.getRequestURI().endsWith("/video.mp4");
        if (inline && format != com.gluttony.core.Format.MP4) throw new NoSuchElementException();
        jobs.withFile(id, path -> {
            try (var file = FileChannel.open(path)) {
                long size = file.size();
                long start = 0, end = size - 1;
                response.setHeader("Accept-Ranges", "bytes");
                String range = request.getHeader("Range");
                if (range != null && request.getHeader("If-Range") == null) {
                    try {
                        var ranges = HttpRange.parseRanges(range);
                        if (ranges.size() != 1) throw new IllegalArgumentException();
                        start = ranges.getFirst().getRangeStart(size);
                        end = ranges.getFirst().getRangeEnd(size);
                        if (start > end || start >= size) throw new IllegalArgumentException();
                    } catch (IllegalArgumentException ex) {
                        response.setStatus(416);
                        response.setHeader("Content-Range", "bytes */" + size);
                        return;
                    }
                    response.setStatus(206);
                    response.setHeader("Content-Range", "bytes " + start + "-" + end + "/" + size);
                }
                long remaining = end - start + 1;
                response.setContentType(format.mime);
                response.setHeader("Content-Disposition", (inline ? "inline" : "attachment") + "; filename=\"gluttony." + format.extension() + "\"");
                response.setContentLengthLong(remaining);
                if ("HEAD".equals(request.getMethod())) return;
                if (inline) jobs.keepPlaying(id);
                file.position(start);
                var buffer = ByteBuffer.allocate(65536);
                while (remaining > 0) {
                    buffer.clear().limit((int) Math.min(buffer.capacity(), remaining));
                    int count = file.read(buffer);
                    if (count < 0) throw new IOException("Unexpected end of file");
                    response.getOutputStream().write(buffer.array(), 0, count);
                    remaining -= count;
                }
            }
        });
    }
}
