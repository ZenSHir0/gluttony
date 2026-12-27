package com.gluttony.jobs;

import com.gluttony.core.Extractor;
import com.gluttony.core.Format;
import com.gluttony.core.ExtractionException;
import com.gluttony.core.ExtractorRegistry;
import com.gluttony.processing.Mp3Encoder;
import com.gluttony.storage.TempStorage;

import java.io.IOException;
import java.io.OutputStream;
import java.net.URI;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.time.Instant;
import java.util.NoSuchElementException;
import java.util.UUID;
import java.util.Base64;
import java.security.SecureRandom;
import java.util.concurrent.*;
import java.util.concurrent.locks.ReentrantLock;

public final class Jobs implements AutoCloseable {
    public enum State { QUEUED, RUNNING, READY, FAILED }
    public record Status(UUID id, State state, Format format, String error) {
        Status(UUID id, State state, Format format) {
            this(id, state, format, null);
        }
    }
    private record Entry(Status status, Path file, Instant expires, Extractor.Post post, ReentrantLock lock) {
        Entry(Status status, Path file, Instant expires, Extractor.Post post) {
            this(status, file, expires, post, new ReentrantLock());
        }
        Entry(Status status, Path file, Instant expires) { this(status, file, expires, null); }
    }
    public record Link(String token, Instant expiresAt) {}
    private final SecureRandom random = new SecureRandom();
    private final ConcurrentMap<String, UUID> tokens = new ConcurrentHashMap<>();
    private final ConcurrentMap<UUID, Link> links = new ConcurrentHashMap<>();

    private final ConcurrentMap<UUID, Entry> entries = new ConcurrentHashMap<>();
    private final ThreadPoolExecutor workers;
    private final ExtractorRegistry registry;
    private final Mp3Encoder encoder;
    private final TempStorage storage;
    private final Duration ttl;
    private final ResourceGuard resources = ResourceGuard.configured();

    public Jobs(ExtractorRegistry registry, Mp3Encoder encoder, TempStorage storage, int threads, Duration ttl) {
        this.registry = registry;
        this.encoder = encoder;
        this.storage = storage;
        this.ttl = ttl;
        workers = new ThreadPoolExecutor(threads, threads, 0, TimeUnit.SECONDS, new ArrayBlockingQueue<>(32));
    }

    public boolean supports(URI url, Format requested) {
        try {
            var extractor = registry.resolve(url);
            return requested == null || extractor.accepts(url, requested);
        } catch (IllegalArgumentException e) {
            return false;
        }
    }

    public synchronized Status submit(URI url, Format requested) {
        Extractor extractor = registry.resolve(url);
        Format format = requested == null ? extractor.defaultFormat(url) : requested;
        if (format != null && !extractor.accepts(url, format)) throw new IllegalArgumentException("Unsupported format");
        if (entries.size() >= 512) throw new RejectedExecutionException("Too many retained jobs");
        resources.check(format);
        UUID id = UUID.randomUUID();
        Status status = new Status(id, State.QUEUED, format);
        entries.put(id, new Entry(status, null, Instant.MAX));
        try {
            long submitted = System.nanoTime();
            workers.execute(() -> run(id, extractor, url, format, submitted));
        } catch (RejectedExecutionException e) {
            entries.remove(id);
            throw e;
        }
        return status;
    }

    private void run(UUID id, Extractor extractor, URI url, Format format, long submitted) {
        long started = System.nanoTime();
        entries.put(id, new Entry(new Status(id, State.RUNNING, format), null, Instant.MAX));
        try (var reservation = resources.reserve(format)) {
            Path dir = storage.create(id);
            if (!resources.enabled() && Files.getFileStore(dir).getUsableSpace() < 2L * 1024 * 1024 * 1024)
                throw new ExtractionException(ExtractionException.Reason.LOW_DISK);
            var source = extractor.fetch(url, dir, format);
            long fetched = System.nanoTime();
            format = source.format();
            Path result = format == Format.MP3 ? encoder.encode(source.file(), dir) : source.file();
            System.getLogger(Jobs.class.getName()).log(System.Logger.Level.INFO,
                    "timing job=" + id + " extractor=" + extractor.getClass().getSimpleName()
                    + " queueMs=" + (started - submitted) / 1_000_000 + " fetchMs=" + (fetched - started) / 1_000_000
                    + " processingMs=" + (System.nanoTime() - fetched) / 1_000_000 + " bytes=" + Files.size(result));
            entries.put(id, new Entry(new Status(id, State.READY, format), result, Instant.now().plus(ttl), source.post()));
        } catch (ResourceGuard.Busy e) {
            entries.put(id, new Entry(new Status(id, State.FAILED, format, "BUSY"), null, Instant.now().plus(ttl)));
        } catch (Exception e) {
            try {
                storage.delete(id);
            } catch (IOException cleanup) {
                e.addSuppressed(cleanup);
            }
            if (e instanceof InterruptedException) Thread.currentThread().interrupt();
            String error = e instanceof ExtractionException failure ? failure.reason().name() : "PROCESSING_FAILED";
            String summary = "Job " + id + " failed extractor=" + extractor.getClass().getSimpleName() + " error=" + error;
            if (e instanceof ExtractionException failure && !failure.diagnostic().isEmpty()) {
                summary += " " + failure.diagnostic();
            }
            System.getLogger(Jobs.class.getName()).log(System.Logger.Level.WARNING, summary, e);
            entries.put(id, new Entry(new Status(id, State.FAILED, format, error), null, Instant.now().plus(ttl)));
        }
    }

    private Entry find(UUID id) {
        Entry entry = entries.get(id);
        if (entry == null || !Instant.now().isBefore(entry.expires)) throw new NoSuchElementException();
        return entry;
    }

    public Status status(UUID id) {
        return find(id).status;
    }

    public Extractor.Post post(UUID id) { return find(id).post; }

    public Link link(UUID id) {
        Entry entry = find(id);
        if (entry.file == null) throw new IllegalStateException();
        entry.lock.lock();
        try {
            find(id);
            return links.computeIfAbsent(id, key -> {
                byte[] bytes = new byte[32];
                random.nextBytes(bytes);
                String token = Base64.getUrlEncoder().withoutPadding().encodeToString(bytes);
                tokens.put(token, key);
                return new Link(token, entry.expires);
            });
        } finally {
            entry.lock.unlock();
        }
    }

    public UUID resolveLink(String token) {
        UUID id = tokens.get(token);
        if (id == null) throw new NoSuchElementException();
        find(id);
        return id;
    }

    public void download(UUID id, OutputStream output) throws IOException {
        withFile(id, path -> Files.copy(path, output));
    }

    @FunctionalInterface
    public interface FileAction {
        void accept(Path path) throws IOException;
    }

    public void withFile(UUID id, FileAction action) throws IOException {
        Entry entry = find(id);
        if (entry.file == null) throw new IllegalStateException();
        entry.lock.lock();
        try {
            find(id);
            action.accept(entry.file);
        } finally {
            entry.lock.unlock();
        }
    }

    public void cleanup() {
        entries.forEach((id, entry) -> {
            if (Instant.now().isBefore(entry.expires)) return;
            if (!entry.lock.tryLock()) return;
            try {
                storage.delete(id);
                entries.remove(id, entry);
                Link link = links.remove(id);
                if (link != null) tokens.remove(link.token);
            } catch (IOException e) {
                System.getLogger(Jobs.class.getName()).log(System.Logger.Level.WARNING, "Cleanup failed", e);
            } finally {
                entry.lock.unlock();
            }
        });
    }

    public void close() {
        workers.shutdownNow();
        workers.close();
    }
}
