package com.gluttony.telegram;

import com.gluttony.core.ExtractionException;
import com.gluttony.jobs.Jobs;
import com.gluttony.media.YtDlpRunner;
import com.gluttony.storage.TempStorage;

import java.io.IOException;
import java.net.URI;
import java.nio.file.Files;
import java.util.*;
import java.util.concurrent.*;
import java.util.concurrent.atomic.AtomicBoolean;

import static com.gluttony.core.Messages.text;

final class MusicPlaylists {
    private static final int PAGE = 100;
    private static final System.Logger LOG = System.getLogger(MusicPlaylists.class.getName());
    private final Map<Long, AtomicBoolean> active = new HashMap<>();
    private final Jobs jobs;
    private final TelegramApi api;
    private final YtDlpRunner runner;

    interface Delivery { boolean send(long chat, URI track); }

    MusicPlaylists(Jobs jobs, TelegramApi api, YtDlpRunner runner) {
        this.jobs = jobs;
        this.api = api;
        this.runner = runner;
    }

    static String playlistId(URI url) {
        if (!"https".equalsIgnoreCase(url.getScheme()) || !"music.youtube.com".equalsIgnoreCase(url.getHost())
                || url.getPort() != -1 || url.getRawUserInfo() != null || url.getRawQuery() == null
                || !"/playlist".equals(url.getRawPath()) && !"/playlist/".equals(url.getRawPath())) return null;
        String id = null;
        for (String part : url.getRawQuery().split("&")) {
            if (!part.startsWith("list=")) continue;
            if (id != null || !part.matches("list=[A-Za-z0-9_-]{2,128}")) return null;
            id = part.substring(5);
        }
        return id;
    }

    synchronized boolean cancel(long chat) {
        var flag = active.get(chat);
        if (flag == null) return false;
        flag.set(true);
        return true;
    }

    void start(long chat, String id, ExecutorService threads, Delivery delivery) throws IOException {
        var cancelled = new AtomicBoolean();
        boolean accepted;
        synchronized (this) {
            accepted = active.size() < 2 && active.putIfAbsent(chat, cancelled) == null;
        }
        if (!accepted) {
            api.text(chat, text("playlist.busy"));
            return;
        }
        try {
            api.text(chat, text("playlist.start"));
            threads.execute(() -> run(chat, id, cancelled, delivery));
        } catch (IOException | RuntimeException e) {
            synchronized (this) { active.remove(chat); }
            throw e;
        }
    }

    private List<String> page(String id, int start) throws IOException, InterruptedException {
        try (var storage = new TempStorage()) {
            var dir = storage.create(UUID.randomUUID());
            // One extra entry tells us whether there is another page.
            runner.run(dir, List.of("--yes-playlist", "--flat-playlist", "--simulate", "--skip-download",
                    "--playlist-start", Integer.toString(start), "--playlist-end", Integer.toString(start + PAGE),
                    "--print", "%(id)s", "--", "https://music.youtube.com/playlist?list=" + id),
                    ExtractionException.Reason.LOOKUP_FAILED);
            var file = dir.resolve("track.txt");
            if (Files.size(file) > 16384) throw new IOException("Oversized playlist page");
            var lines = Files.readAllLines(file);
            if (lines.size() > PAGE + 1) throw new IOException("Invalid playlist page");
            return lines;
        }
    }

    private void run(long chat, String id, AtomicBoolean cancelled, Delivery delivery) {
        int sent = 0, skipped = 0;
        String result = "playlist.done";
        try {
            for (int start = 1; !cancelled.get(); start += PAGE) {
                int first = start;
                var lines = jobs.lookup(() -> page(id, first)).get();
                if (lines.isEmpty()) { result = "playlist.unavailable"; break; }
                for (String video : lines.subList(0, Math.min(PAGE, lines.size()))) {
                    if (cancelled.get()) break;
                    if (Thread.interrupted()) throw new InterruptedException();
                    if (!video.matches("[A-Za-z0-9_-]{11}")) { skipped++; continue; }
                    URI track = URI.create("https://music.youtube.com/watch?v=" + video);
                    if (delivery.send(chat, track)) sent++;
                    else skipped++;
                }
                if (lines.size() <= PAGE) break;
            }
        } catch (InterruptedException stopped) {
            Thread.currentThread().interrupt();
            return;
        } catch (RejectedExecutionException busy) {
            result = "playlist.paused";
        } catch (ExecutionException | RuntimeException failed) {
            result = "playlist.unavailable";
            LOG.log(System.Logger.Level.WARNING, "Playlist failed: " + failed.getClass().getSimpleName());
        } finally {
            synchronized (this) { active.remove(chat); }
        }
        try {
            api.text(chat, text(cancelled.get() ? "playlist.stopped" : result)
                    + "\n" + text("playlist.summary").replace("{sent}", Integer.toString(sent))
                    .replace("{skipped}", Integer.toString(skipped)));
        } catch (IOException ignored) {
            LOG.log(System.Logger.Level.WARNING, "Playlist summary delivery failed");
        }
    }
}
