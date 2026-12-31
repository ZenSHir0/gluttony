package com.gluttony.telegram;

import com.gluttony.PublicDownloads;
import com.gluttony.core.Format;
import com.gluttony.jobs.Jobs;
import tools.jackson.databind.JsonNode;

import java.io.IOException;
import java.net.URI;
import java.util.*;
import java.util.concurrent.*;

final class InlineSearch {
    private static final System.Logger LOG = System.getLogger(InlineSearch.class.getName());

    private record Key(long user, URI track) {}

    private final long cacheChat;
    private final Semaphore archiving = new Semaphore(1);
    private final Map<Key,String> audio = new LinkedHashMap<>();
    private final Map<Long,String> latest = new ConcurrentHashMap<>();
    private static final class Lookup {
        final long created = System.nanoTime();
        volatile java.nio.file.Path output;
        List<SoundCloudSearch.Track> local = List.of();
        volatile Future<List<SoundCloudSearch.Track>> task;
    }
    private final LinkedHashMap<String, Lookup> searches = new LinkedHashMap<>(256, 0.75f, true);
    private final Map<Long,String> typing = new HashMap<>();
    private final Map<Key, UUID> preparing = new HashMap<>();
    private final SoundCloudSearch search;
    private final Jobs jobs;
    private final TelegramApi api;
    private final PublicDownloads downloads;
    private final SharedRequests shared;
    private final ExecutorService threads;

    InlineSearch(SoundCloudSearch search, Jobs jobs, TelegramApi api, PublicDownloads downloads,
                 SharedRequests shared, ExecutorService threads, long cacheChat) {
        this.cacheChat = cacheChat;
        this.search = search;
        this.jobs = jobs;
        this.api = api;
        this.downloads = downloads;
        this.shared = shared;
        this.threads = threads;
    }

    synchronized void remember(long user, URI url, List<TelegramApi.Batch> batches) {
        if (!"soundcloud.com".equals(url.getHost()) || batches.isEmpty() || batches.getFirst().files().isEmpty()) return;
        var file = batches.getFirst().files().getFirst();
        if (!"audio".equals(file.get("type")) || !(file.get("media") instanceof String id)) return;
        if (audio.size() >= 512) audio.remove(audio.keySet().iterator().next());
        audio.put(new Key(user, url), id);
    }

    void query(long user, JsonNode update) {
        String id = update.path("id").asString("");
        if (id.isBlank() || (latest.size() >= 64 && !latest.containsKey(user))) return;
        String term = update.path("query").asString("").replaceAll("(?U)[\\s\\p{Cc}]+", " ").strip().toLowerCase(Locale.ROOT);
        boolean known;
        synchronized (searches) {
            latest.put(user, id);
            known = searches.containsKey(term);
            String previous = typing.put(user, term);
            if (previous != null && !previous.equals(term) && !typing.containsValue(previous)) {
                Lookup old = searches.get(previous);
                if (old != null && !old.task.isDone() && old.task.cancel(true)) searches.remove(previous);
            }
        }
        threads.execute(() -> {
            try {
                String offset = update.path("offset").asString("");

                if (!id.equals(latest.get(user))) return;
                int length = term.codePointCount(0, term.length());
                if (length < 2 || length > 150 || !offset.matches("(?:[1-9]|1[0-9])?")) {
                    api.inlineResults(id, List.of());
                    return;
                }
                var local = known ? List.<SoundCloudSearch.Track>of() : search.local(term);
                if (!known && offset.isEmpty() && local.size() < 5) Thread.sleep(180);
                respond(user, id, term, offset.isEmpty() ? 0 : Integer.parseInt(offset), local);
            } catch (InterruptedException stopped) {
                Thread.currentThread().interrupt();
            } catch (IOException | RuntimeException e) {
                LOG.log(System.Logger.Level.WARNING, "inlineSearch replyFailed=" + e.getClass().getSimpleName());
            } finally {
                synchronized (searches) {
                    if (latest.remove(user, id)) typing.remove(user);
                }
            }
        });
    }

    private Lookup lookup(long user, String id, String term, List<SoundCloudSearch.Track> local) {
        synchronized (searches) {
            if (!id.equals(latest.get(user))) return null;
            long now = System.nanoTime();
            searches.values().removeIf(item -> item.task.isDone() &&
                    (item.task.state() != Future.State.SUCCESS || item.task.resultNow().isEmpty()
                            || now - item.created > TimeUnit.MINUTES.toNanos(15)));
            Lookup existing = searches.get(term);
            if (existing != null) return existing;
            if (searches.values().stream().filter(item -> !item.task.isDone()).count() >= 3)
                throw new RejectedExecutionException();
            if (searches.size() >= 256) {
                var iterator = searches.values().iterator();
                while (iterator.hasNext()) {
                    if (iterator.next().task.isDone()) {
                        iterator.remove();
                        break;
                    }
                }
            }
            Lookup item = new Lookup();
            if (local.size() >= 5) item.local = local;
            if (local.size() == SoundCloudSearch.RESULT_LIMIT) {
                item.task = CompletableFuture.completedFuture(local);
            } else item.task = jobs.search(() -> {
                long start = System.nanoTime();
                var tracks = search.find(term, true, path -> item.output = path);
                LOG.log(System.Logger.Level.INFO, "inlineSearch queueMs=" + (start - item.created) / 1_000_000
                        + " lookupMs=" + (System.nanoTime() - start) / 1_000_000 + " eligible=" + tracks.size());
                item.output = null;
                return tracks;
            });
            searches.put(term, item);
            return item;
        }
    }

    private void respond(long user, String id, String term, int offset, List<SoundCloudSearch.Track> local) throws InterruptedException, IOException {
        long start = System.nanoTime();
        List<SoundCloudSearch.Track> tracks = List.of();
        String outcome = "busy";
        try {
            Lookup item = lookup(user, id, term, local);
            if (item == null) return;
            boolean cached = item.task.isDone();
            if (offset == 0 && !cached && !item.local.isEmpty()) {
                tracks = item.local;
                outcome = "partial";
            } else while (id.equals(latest.get(user))) {
                try {
                    tracks = merge(item.local, item.task.get(150, TimeUnit.MILLISECONDS));
                    outcome = cached ? "cached" : "complete";
                    break;
                } catch (TimeoutException pending) {
                    long elapsed = System.nanoTime() - start;
                    try {
                        tracks = merge(item.local, search.partial(item.output));
                    } catch (IOException | tools.jackson.core.JacksonException writing) {
                        // The worker may have finished and removed its temporary directory.
                    }
                    int fresh = tracks.size() - offset;
                    if (fresh >= 5 || tracks.size() >= SoundCloudSearch.RESULT_LIMIT
                            || (fresh > 0 && elapsed >= TimeUnit.SECONDS.toNanos(3))
                            || elapsed >= TimeUnit.SECONDS.toNanos(6)) {
                        outcome = fresh <= 0 ? "pending" : "partial";
                        break;
                    }
                }
            }
        } catch (CancellationException | RejectedExecutionException busy) {
            outcome = "busy";
        } catch (ExecutionException failed) {
            outcome = "failed";
            LOG.log(System.Logger.Level.WARNING, "inlineSearch failed=" + failed.getCause().getClass().getSimpleName());
        }
        if (!id.equals(latest.get(user))) return;
        // yt-dlp appends rows. Rank only the unseen suffix so later hits cannot displace sent tracks.
        var unseen = tracks.subList(Math.min(offset, tracks.size()), tracks.size());
        var rows = results(user, TrackRanking.best(term, unseen, SoundCloudSearch.RESULT_LIMIT - offset));
        String next = outcome.equals("partial") && !rows.isEmpty() && tracks.size() < SoundCloudSearch.RESULT_LIMIT
                ? Integer.toString(tracks.size()) : "";
        LOG.log(System.Logger.Level.INFO, "inlineSearch outcome=" + outcome + " results=" + rows.size()
                + " elapsedMs=" + (System.nanoTime() - start) / 1_000_000);
        if (offset > 0 || outcome.equals("partial")) api.inlinePage(id, rows, next, false);
        else if (rows.isEmpty() && !outcome.equals("complete") && !outcome.equals("cached"))
            api.inlineNotice(id, outcome.equals("pending") ? "sc.inline.pending" : "sc.inline.retry");
        else api.inlineResults(id, rows);
    }

    private static List<SoundCloudSearch.Track> merge(List<SoundCloudSearch.Track> prefix,
                                                       List<SoundCloudSearch.Track> fresh) {
        if (prefix.isEmpty()) return fresh;
        var rows = new LinkedHashMap<String, SoundCloudSearch.Track>();
        for (var t : prefix) rows.put(t.id(), t);
        for (var t : fresh) rows.putIfAbsent(t.id(), t);
        return List.copyOf(rows.values());
    }

    private synchronized List<Map<String,Object>> results(long user, List<SoundCloudSearch.Track> tracks) {
        List<Map<String,Object>> rows = new ArrayList<>();
        for (var track : tracks) {
            String id = UUID.randomUUID().toString();
            if (!track.downloadable()) continue;
            String file = search.index == null ? null : search.index.file(track.id());
            if (file == null) file = audio.get(new Key(user, track.url()));
            if (file != null) {
                rows.add(Map.of("type", "audio", "id", id, "audio_file_id", file));
            } else if (downloads.enabled()) {
                var url = downloads.offerAudio(() -> startAudio(user, track));
                rows.add(Map.of("type", "audio", "id", id, "audio_url", url,
                        "title", track.title(), "performer", track.artist()));
            }
        }
        return rows;
    }

    private synchronized UUID startAudio(long user, SoundCloudSearch.Track result) {
        URI track = result.url();
        Key key = new Key(user, track);
        UUID existing = preparing.get(key);
        if (existing != null) return existing;
        if (shared.check(user) != MessageBudget.Decision.ACCEPT) throw new RejectedExecutionException();
        var work = shared.join(jobs, track, Format.MP3, user);
        preparing.put(key, work.job);
        jobs.completion(work.job).whenComplete((status, error) -> {
            shared.leave(work, user);
            if (status != null && status.state() == Jobs.State.READY && cacheChat < 0 && search.index != null
                    && !threads.isShutdown() && archiving.tryAcquire()) {
                try {
                    threads.execute(() -> {
                        try {
                            if (search.index.file(result.id()) == null) {
                                String link = downloads.offerAudio(() -> work.job);
                                String file = api.archiveAudio(cacheChat, link);
                                search.index.remember(result.id(), file);
                            }
                        } catch (IOException | RuntimeException e) {
                            LOG.log(System.Logger.Level.WARNING, "Inline audio cache upload failed");
                        } finally { archiving.release(); }
                    });
                } catch (RejectedExecutionException stopped) { archiving.release(); }
            }
            synchronized (this) { preparing.remove(key, work.job); }
        });
        return work.job;
    }
}
