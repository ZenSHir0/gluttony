package com.gluttony;

import com.gluttony.jobs.Jobs;
import com.gluttony.core.Format;
import jakarta.servlet.http.HttpServletResponse;
import org.springframework.http.HttpStatus;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.web.bind.annotation.*;

import java.io.IOException;
import java.net.URI;
import java.util.NoSuchElementException;
import java.util.UUID;
import java.util.concurrent.RejectedExecutionException;

@RestController
@RequestMapping("/api/v1/jobs")
public class JobController {
    public record Request(URI url, String format) {}
    private final Jobs jobs;

    public JobController(Jobs jobs) {
        this.jobs = jobs;
    }

    @Scheduled(fixedDelay = 60000)
    void cleanup() {
        jobs.cleanup();
    }

    @PostMapping
    @ResponseStatus(HttpStatus.ACCEPTED)
    Jobs.Status create(@RequestBody Request request) {
        return jobs.submit(request.url(), request.format() == null ? null :
                Format.valueOf(request.format().toUpperCase(java.util.Locale.ROOT)));
    }

    @GetMapping("/{id}")
    Jobs.Status status(@PathVariable("id") UUID id) {
        return jobs.status(id);
    }

    @GetMapping("/{id}/download")
    void download(@PathVariable("id") UUID id, HttpServletResponse response) throws IOException {
        Jobs.Status status = jobs.status(id);
        if (status.state() != Jobs.State.READY) throw new IllegalStateException();
        Format format = status.format();
        response.setContentType(format.mime);
        response.setHeader("Content-Disposition", "attachment; filename=\"" + id + "." + format.extension() + "\"");
        jobs.download(id, response.getOutputStream());
    }

    @ExceptionHandler({IllegalArgumentException.class, NoSuchElementException.class,
            IllegalStateException.class, RejectedExecutionException.class})
    void error(RuntimeException e, HttpServletResponse response) throws IOException {
        response.reset();
        int code = switch (e) {
            case NoSuchElementException ignored -> 404;
            case IllegalStateException ignored -> 409;
            case RejectedExecutionException ignored -> 429;
            default -> 400;
        };
        response.sendError(code);
    }
}
