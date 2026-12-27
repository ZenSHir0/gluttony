package com.gluttony.jobs;

import com.gluttony.core.*;
import com.gluttony.storage.TempStorage;
import java.io.IOException;
import java.net.URI;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.*;
import java.util.*;
import java.util.concurrent.CopyOnWriteArrayList;
import org.junit.jupiter.api.Test;
import static com.gluttony.jobs.ResourceGuard.MIB;
import static org.junit.jupiter.api.Assertions.*;

class VideoEvictionTest {
    private volatile long seconds;
    private volatile long budget = 4000;
    private final List<Path> files = new CopyOnWriteArrayList<>();
    private final Clock clock = new Clock() {
        public ZoneId getZone() { return ZoneOffset.UTC; }
        public Clock withZone(ZoneId zone) { return Clock.fixed(instant(), zone); }
        public Instant instant() { return Instant.ofEpochSecond(seconds); }
    };

    private Jobs create(TempStorage storage) {
        var guard = new ResourceGuard(() -> new ResourceGuard.Space(500*MIB, 4000*MIB,
                (budget - 400 * files.stream().filter(Files::exists).count()) * MIB, 3000*MIB));
        Extractor extractor = new Extractor() {
            public boolean supports(URI url) { return true; }
            public Format defaultFormat() { return Format.MP4; }
            public Path extract(URI url, Path dir, Format format) throws IOException {
                var file = Files.createFile(dir.resolve("video.mp4"));
                files.add(file);
                return file;
            }
        };
        return new Jobs(new ExtractorRegistry(List.of(extractor)), null, storage, 1, Duration.ofHours(1), guard, clock);
    }

    private UUID video(Jobs jobs) throws IOException {
        var id = jobs.submit(URI.create("https://example.org/video"), Format.MP4).id();
        for (int i = 0; i < 200 && jobs.status(id).state() != Jobs.State.READY; i++) {
            try { Thread.sleep(10); } catch (InterruptedException e) { throw new IOException(e); }
        }
        assertEquals(Jobs.State.READY, jobs.status(id).state());
        seconds += 31;
        return id;
    }

    @Test void removesOnlyAsManyOldestAsNeeded() throws IOException {
        try (var storage = new TempStorage(); var jobs = create(storage)) {
            var first = jobs.link(video(jobs));
            var second = jobs.link(video(jobs));
            var third = video(jobs);
            budget = 1700;
            video(jobs);
            assertThrows(NoSuchElementException.class, () -> jobs.resolveLink(first.token()));
            assertThrows(NoSuchElementException.class, () -> jobs.resolveLink(second.token()));
            assertEquals(Jobs.State.READY, jobs.status(third).state());
            assertEquals(2, files.stream().filter(Files::exists).count());
        }
    }

    @Test void skipsOpenAndRecentlyStreamedFiles() throws IOException {
        try (var storage = new TempStorage(); var jobs = create(storage)) {
            var first = video(jobs);
            var second = video(jobs);
            var third = video(jobs);
            jobs.withFile(second, path -> jobs.keepPlaying(second));
            budget = 2100;
            jobs.withFile(first, path -> video(jobs));
            assertThrows(NoSuchElementException.class, () -> jobs.status(third));
            assertEquals(Jobs.State.READY, jobs.status(first).state());
            assertEquals(Jobs.State.READY, jobs.status(second).state());
        }
    }
}
