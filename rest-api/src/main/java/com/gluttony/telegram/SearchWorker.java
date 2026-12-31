package com.gluttony.telegram;

import tools.jackson.databind.ObjectMapper;
import java.io.*;
import java.nio.file.*;
import java.util.List;
import java.util.concurrent.*;
import static java.nio.charset.StandardCharsets.UTF_8;

// One caller at a time, via Jobs.search. A broken protocol must never leak rows to the next query.
public final class SearchWorker implements AutoCloseable {
    private final Path binary;
    private final Path plugins;
    private final ObjectMapper json = new ObjectMapper();
    private Process child;
    private BlockingQueue<String> lines;
    private boolean pending;
    private boolean closed;
    private long retryAt;

    public SearchWorker(Path executable) {
        this(executable, Path.of(System.getProperty("gluttony.searchPlugins",
                executable.toAbsolutePath().resolveSibling("plugins").toString())));
    }

    SearchWorker(Path executable, Path plugins) {
        this.binary = executable.toAbsolutePath();
        this.plugins = plugins;
    }

    void warmUp() {
        try { start(); }
        catch (IOException ignored) { /* find retries with CLI fallback */ }
    }

    private synchronized boolean start() throws IOException {
        if (closed || System.currentTimeMillis() < retryAt ||
                !Files.isRegularFile(plugins.resolve("metadata/yt_dlp_plugins/extractor/metadata.py"))) return false;
        if (child != null && child.isAlive()) return true;
        var pb = new ProcessBuilder(binary.toString(), "--ignore-config", "--no-plugin-dirs",
                "--plugin-dirs", plugins.toAbsolutePath().toString(), "--quiet", "--no-warnings",
                "--socket-timeout", "8", "--retries", "0", "--flat-playlist", "--simulate",
                "--skip-download", "--encoding", "utf-8");
        String proxy = System.getProperty("https.proxyHost", "");
        if (!proxy.isBlank()) pb.command().addAll(List.of("--proxy", "http://" + proxy + ":" +
                System.getProperty("https.proxyPort", "443")));
        pb.command().addAll(List.of("--", "scsearch1:worker"));
        pb.environment().put("GLUTTONY_SEARCH_WORKER", "1");
        child = pb.redirectError(ProcessBuilder.Redirect.DISCARD).start();
        pending = false;
        lines = new ArrayBlockingQueue<>(54);
        var queue = lines;
        var source = child;
        Thread.ofPlatform().daemon().name("sc-metadata").start(() -> {
            try (var reader = source.inputReader(UTF_8)) {
                for (String line; (line = reader.readLine()) != null;) {
                    if (!queue.offer(line)) break;
                }
            } catch (IOException ignored) {
                // A failed worker is restarted by the next search.
            } finally {
                queue.offer("EOF");
            }
        });
        return true;
    }

    boolean find(Path target, int limit, String term) throws InterruptedException {
        try {
            if (!start()) return false;
            long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(12);
            // An interrupted caller leaves at most one response to drain. Never restart
            // Python on every keystroke or append the previous query's rows to this one.
            if (pending) receive(OutputStream.nullOutputStream(), 50, deadline);
            OutputStream pipe;
            synchronized (this) {
                if (closed) throw new InterruptedException();
                pipe = child.getOutputStream();
            }
            pipe.write((json.writeValueAsString(List.of(limit, term)) + "\n").getBytes(UTF_8));
            pipe.flush();
            pending = true;
            try (var file = Files.newOutputStream(target)) {
                receive(file, limit, deadline);
            }
            return true;
        } catch (IOException | TimeoutException unavailable) {
            stop();
            retryAt = System.currentTimeMillis() + 60000;
            System.getLogger(getClass().getName()).log(System.Logger.Level.WARNING, "SoundCloud worker unavailable, using CLI");
            return false;
        }
    }

    private void receive(OutputStream file, int limit, long deadline)
            throws InterruptedException, IOException, TimeoutException {
        int bytes = 0, count = 0;
        while (true) {
            String line = lines.poll(deadline - System.nanoTime(), TimeUnit.NANOSECONDS);
            if (line == null) throw new TimeoutException();
            if ("READY".equals(line)) continue;
            if ("DONE".equals(line)) {
                pending = false;
                return;
            }
            byte[] row = (line + "\n").getBytes(UTF_8);
            if (!line.startsWith("{") || ++count > limit || (bytes += row.length) > 65536)
                throw new IOException("Invalid search response");
            file.write(row);
        }
    }

    private synchronized void stop() {
        if (child != null && child.isAlive()) {
            child.descendants().forEach(ProcessHandle::destroyForcibly);
            child.destroyForcibly();
            child = null;
        }
    }

    @Override public synchronized void close() {
        closed = true;
        stop();
    }
}
