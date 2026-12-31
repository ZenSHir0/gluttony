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
    static final int RESULT_LIMIT = 20;
    private final ObjectMapper json = new ObjectMapper();
    record Track(URI url, String title, String artist, boolean downloadable, String id, String license) {
        Track(URI url, String title, String artist, boolean downloadable) {
            this(url, title, artist, downloadable, "", "");
        }
        String label() { return artist.isEmpty() ? title : artist + " — " + title; }
    }
    private record Choice(long chat, URI url, long created) {}
    private final Map<String, Choice> choices = new LinkedHashMap<>();
    private final Set<Long> pending = new HashSet<>();
    private final YtDlpRunner runner;
    private final Jobs jobs;
    private final TelegramApi api;

    final TrackIndex index;
    private final SearchWorker worker;

    SoundCloudSearch(YtDlpRunner runner, Jobs jobs, TelegramApi api, SearchWorker worker, TrackIndex index) {
        this.index = index;
        this.worker = worker;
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
                    var tracks = jobs.search(() -> find(term, false, ignored -> {})).get();
                    if (tracks.isEmpty()) api.text(chat, text("sc.empty"));
                    else api.tracks(chat, text("sc.results"), buttons(chat, TrackRanking.best(term, tracks, RESULT_LIMIT)));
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

    void warmUp() {
        if (worker != null) {
            try { jobs.search(() -> { worker.warmUp(); return null; }); }
            catch (RejectedExecutionException ignored) { /* Try again on demand. */ }
        }
    }

    List<Track> find(String query, boolean audioOnly, java.util.function.Consumer<java.nio.file.Path> output) throws IOException, InterruptedException {
        try (var storage = new TempStorage()) {
            var dir = storage.create(UUID.randomUUID());
            String limit = audioOnly ? "50" : Integer.toString(RESULT_LIMIT);
            output.accept(dir.resolve("track.txt"));
            if (worker == null || !worker.find(dir.resolve("track.txt"), Integer.parseInt(limit), query))
                runner.run(dir, List.of("--lazy-playlist", "--yes-playlist", "--playlist-end", limit, "--flat-playlist",
                    "--simulate", "--skip-download", "--encoding", "utf-8", "--print",
                    "%(.{id,webpage_url,title,uploader,license})j", "--", "scsearch" + limit + ":" + query),
                    ExtractionException.Reason.LOOKUP_FAILED);
            var file = dir.resolve("track.txt");
            if (Files.size(file) > 65536) throw new IOException("Oversized search response");
            var rows = parse(Files.readAllLines(file), false);
            if (index != null) index.save(rows);
            return audioOnly ? rows.stream().filter(Track::downloadable).toList() : rows;
        }
    }

    // Only decode complete JSON lines. yt-dlp may still be writing a multi-byte character.
    List<Track> partial(java.nio.file.Path file) throws IOException {
        if (file == null || !Files.isRegularFile(file)) return List.of();
        try (var stream = Files.newInputStream(file)) {
            byte[] data = stream.readNBytes(65536);
            int end = data.length;
            while (end > 0 && data[end - 1] != '\n') end--;
            return parse(new String(data, 0, end, java.nio.charset.StandardCharsets.UTF_8).lines().toList(), true);
        }
    }

    private List<Track> parse(List<String> lines, boolean audioOnly) {
        var tracks = new ArrayList<Track>();
        var ids = new HashSet<String>();
        var links = new HashSet<String>();
        for (String line : lines) {
            if (line.isBlank()) continue;
            var item = json.readTree(line);
            String link = item.path("webpage_url").asString("");
            if (!link.matches("https://soundcloud[.]com/[A-Za-z0-9_-]+/[A-Za-z0-9_-]+/?")) continue;
            URI url = URI.create(link);
            if (!jobs.supports(url, Format.MP3)) continue;
            String name = item.path("title").asString("").strip();
            if (name.isEmpty()) continue;
            String artist = item.path("uploader").asString("").strip();
            artist = artist.replaceAll("(?U)[\\s\\p{Cc}]+", " ");
            if (artist.codePointCount(0, artist.length()) > 48) artist = artist.substring(0, artist.offsetByCodePoints(0, 48));
            name = name.replaceAll("(?U)[\\s\\p{Cc}]+", " ");
            if (name.codePointCount(0, name.length()) > 55) name = name.substring(0, name.offsetByCodePoints(0, 54)) + "…";
            boolean allowed = false;
            String id = item.path("id").asString("");
            if (id.matches("[0-9]+")) {
                try {
                    String license = item.path("license").asString("");
                    MediaLicense.downloadFilter(id, license);
                    if (jobs.extractorFor(url) instanceof com.gluttony.soundcloud.SoundCloudExtractor sc)
                        sc.remember(url, id, license);
                    allowed = true;
                } catch (ExtractionException unavailable) {
                    // Only offer the original page.
                }
            }
            if (audioOnly && !allowed) continue;
            if (!links.add(link.replaceFirst("/$", ""))) continue;
            if (id.matches("[0-9]+") && !ids.add(id)) continue;
            tracks.add(new Track(url, name, artist, allowed, id, item.path("license").asString("")));
        }
        return tracks;
    }

    List<Track> local(String term) {
        if (index == null) return List.of();
        return index.search(term).stream().filter(t -> {
            try {
                MediaLicense.downloadFilter(t.id, t.license);
                if (!t.id.matches("[0-9]+") || !"soundcloud.com".equals(t.url.getHost())
                        || !jobs.supports(t.url, Format.MP3)) return false;
                if (jobs.extractorFor(t.url) instanceof com.gluttony.soundcloud.SoundCloudExtractor sc)
                    sc.remember(t.url, t.id, t.license);
                return true;
            } catch (ExtractionException invalid) { return false; }
        }).toList();
    }

    void rememberUpload(URI url, java.nio.file.Path mp3, List<TelegramApi.Batch> batches) {
        if (index == null || !(jobs.extractorFor(url) instanceof com.gluttony.soundcloud.SoundCloudExtractor)
                || batches.isEmpty() || batches.getFirst().files().isEmpty()) return;
        var file = batches.getFirst().files().getFirst();
        if (!"audio".equals(file.get("type")) || !(file.get("media") instanceof String telegramId)) return;
        try {
            var matched = mp3.resolveSibling("matched.txt");
            String id = Files.exists(matched) ? Files.readString(matched).strip()
                    : Files.readString(mp3.resolveSibling("track.txt")).strip().split(":", 3)[1];
            index.remember(id, telegramId);
        } catch (IOException | IndexOutOfBoundsException ignored) { /* Optional cache. */ }
    }

    private synchronized List<List<Map<String, String>>> buttons(long chat, List<Track> tracks) {
        var rows = new ArrayList<List<Map<String, String>>>();
        for (var track : tracks) {
            String label = track.label();
            if (label.codePointCount(0, label.length()) > 55) label = label.substring(0, label.offsetByCodePoints(0, 54)) + "…";
            if (track.downloadable) {
                String key = "sc:" + UUID.randomUUID();
                if (choices.size() >= 1024) choices.remove(choices.keySet().iterator().next());
                choices.put(key, new Choice(chat, track.url, System.nanoTime()));
                rows.add(List.of(Map.of("text", text("sc.download") + " " + label, "callback_data", key)));
            } else {
                rows.add(List.of(Map.of("text", text("sc.open") + " " + label, "url", track.url.toString())));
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
