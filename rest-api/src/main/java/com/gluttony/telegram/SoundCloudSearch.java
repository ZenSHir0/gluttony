package com.gluttony.telegram;

import com.gluttony.core.ExtractionException;
import com.gluttony.core.Format;
import com.gluttony.jobs.Jobs;
import com.gluttony.license.MediaLicense;
import com.gluttony.media.YtDlpRunner;
import com.gluttony.storage.TempStorage;
import tools.jackson.databind.ObjectMapper;

import java.io.IOException;
import java.net.URI;
import java.nio.file.Files;
import java.util.*;
import java.util.concurrent.*;

import static com.gluttony.core.Messages.text;

final class SoundCloudSearch {
    private record Track(URI url, String title, boolean downloadable) {}
    private record Choice(long chat, URI url, long created) {}
    private final Map<String, Choice> choices = new LinkedHashMap<>();
    private final Set<Long> pending = new HashSet<>();
    private final YtDlpRunner runner;
    private final Jobs jobs;
    private final TelegramApi api;

    SoundCloudSearch(YtDlpRunner runner, Jobs jobs, TelegramApi api) {
        this.runner = runner;
        this.jobs = jobs;
        this.api = api;
    }

    void start(long chat, String query, ExecutorService threads) throws IOException {
        query = query.replaceAll("(?U)[\\s\\p{Cc}]+", " ").strip();
        if (query.isEmpty() || query.codePointCount(0, query.length()) > 150) {
            api.text(chat, text("sc.usage"));
            return;
        }
        boolean accepted;
        synchronized (pending) {
            accepted = pending.size() < 3 && pending.add(chat);
        }
        if (!accepted) {
            api.text(chat, text("busy"));
            return;
        }
        String term = query;
        try {
            api.text(chat, text("sc.wait"));
            threads.execute(() -> {
                try {
                    var tracks = jobs.lookup(() -> find(term)).get();
                    if (tracks.isEmpty()) api.text(chat, text("sc.empty"));
                    else api.tracks(chat, text("sc.results"), buttons(chat, tracks));
                } catch (InterruptedException stopped) {
                    Thread.currentThread().interrupt();
                } catch (ExecutionException | RejectedExecutionException e) {
                    boolean busy = e instanceof RejectedExecutionException || e.getCause() instanceof RejectedExecutionException;
                    try { api.text(chat, text(busy ? "busy" : "sc.failed")); }
                    catch (IOException ignored) { /* Telegram unavailable */ }
                } catch (IOException ignored) {
                    // Avoid retrying a possibly delivered message.
                } finally {
                    synchronized (pending) { pending.remove(chat); }
                }
            });
        } catch (IOException | RuntimeException e) {
            synchronized (pending) { pending.remove(chat); }
            throw e;
        }
    }

    private List<Track> find(String query) throws IOException, InterruptedException {
        try (var storage = new TempStorage()) {
            var dir = storage.create(UUID.randomUUID());
            runner.run(dir, List.of("--yes-playlist", "--playlist-end", "5", "--flat-playlist",
                    "--simulate", "--skip-download", "--encoding", "utf-8", "--print",
                    "%(.{id,webpage_url,title,uploader,license})j", "--", "scsearch5:" + query),
                    ExtractionException.Reason.LOOKUP_FAILED);
            var file = dir.resolve("track.txt");
            if (Files.size(file) > 65536) throw new IOException("Oversized search response");
            var tracks = new ArrayList<Track>();
            var json = new ObjectMapper();
            for (String line : Files.readAllLines(file)) {
                if (line.isBlank()) continue;
                var item = json.readTree(line);
                String link = item.path("webpage_url").asString("");
                if (!link.matches("https://soundcloud[.]com/[A-Za-z0-9_-]+/[A-Za-z0-9_-]+/?")) continue;
                URI url = URI.create(link);
                if (!jobs.supports(url, Format.MP3)) continue;
                String name = item.path("title").asString("").strip();
                if (name.isEmpty()) continue;
                String artist = item.path("uploader").asString("").strip();
                if (!artist.isEmpty()) name = artist + " — " + name;
                name = name.replaceAll("(?U)[\\s\\p{Cc}]+", " ");
                if (name.codePointCount(0, name.length()) > 55) name = name.substring(0, name.offsetByCodePoints(0, 54)) + "…";
                boolean allowed = false;
                String id = item.path("id").asString("");
                if (id.matches("[0-9]+")) {
                    try {
                        MediaLicense.downloadFilter(id, item.path("license").asString(""));
                        allowed = true;
                    } catch (ExtractionException unavailable) {
                        // Only offer the original page.
                    }
                }
                tracks.add(new Track(url, name, allowed));
                if (tracks.size() == 5) break;
            }
            return tracks;
        }
    }

    private synchronized List<List<Map<String, String>>> buttons(long chat, List<Track> tracks) {
        var rows = new ArrayList<List<Map<String, String>>>();
        for (var track : tracks) {
            if (track.downloadable) {
                String key = "sc:" + UUID.randomUUID();
                if (choices.size() >= 1024) choices.remove(choices.keySet().iterator().next());
                choices.put(key, new Choice(chat, track.url, System.nanoTime()));
                rows.add(List.of(Map.of("text", text("sc.download") + " " + track.title, "callback_data", key)));
            } else {
                rows.add(List.of(Map.of("text", text("sc.open") + " " + track.title, "url", track.url.toString())));
            }
        }
        return rows;
    }

    synchronized URI resolve(long chat, String key) {
        Choice choice = choices.get(key);
        if (choice == null || choice.chat != chat) return null;
        if (System.nanoTime() - choice.created >= TimeUnit.MINUTES.toNanos(15)) {
            choices.remove(key);
            return null;
        }
        return choice.url;
    }
}
