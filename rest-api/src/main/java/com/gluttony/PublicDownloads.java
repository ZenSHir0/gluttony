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

    @GetMapping("/d/{token:[A-Za-z0-9_-]{43}}")
    void download(@PathVariable("token") String token, HttpServletRequest request,
                  HttpServletResponse response) throws IOException {
        response.setHeader("Cache-Control", "private, no-store");
        response.setHeader("Referrer-Policy", "no-referrer");
        response.setHeader("X-Content-Type-Options", "nosniff");
        if (!enabled()) throw new NoSuchElementException();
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

    private void transfer(UUID id, HttpServletRequest request, HttpServletResponse response) throws IOException {
        var format = jobs.status(id).format();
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
                response.setHeader("Content-Disposition", "attachment; filename=\"gluttony." + format.extension() + "\"");
                response.setContentLengthLong(remaining);
                if ("HEAD".equals(request.getMethod())) return;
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
