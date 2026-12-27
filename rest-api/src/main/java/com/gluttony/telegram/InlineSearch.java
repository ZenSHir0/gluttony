package com.gluttony.telegram;

import com.gluttony.PublicDownloads;
import com.gluttony.core.Format;
import com.gluttony.jobs.Jobs;
import tools.jackson.databind.JsonNode;

import java.io.IOException;
import java.net.URI;
import java.util.*;
import java.util.concurrent.*;
import static com.gluttony.core.Messages.text;

final class InlineSearch {
    private static final System.Logger LOG = System.getLogger(InlineSearch.class.getName());
    private record Choice(long user, SoundCloudSearch.Track track, long created) {}
    private record Key(long user, URI track) {}
    private final Map<String,Choice> choices = new LinkedHashMap<>();
    private final Map<Key,String> audio = new LinkedHashMap<>();
    private final Map<Long,String> latest = new ConcurrentHashMap<>();
    private final Semaphore slots = new Semaphore(3);
    private final SoundCloudSearch search;
    private final Jobs jobs;
    private final TelegramApi api;
    private final PublicDownloads downloads;
    private final SharedRequests shared;
    private final ExecutorService threads;

    InlineSearch(SoundCloudSearch search, Jobs jobs, TelegramApi api, PublicDownloads downloads,
                 SharedRequests shared, ExecutorService threads) {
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
        String term = update.path("query").asString("").replaceAll("(?U)[\\s\\p{Cc}]+", " ").strip();
        latest.put(user, id);
        threads.execute(() -> {
            try {
                Thread.sleep(350);
                if (!id.equals(latest.get(user))) return;
                int length = term.codePointCount(0, term.length());
                if (length < 2 || length > 150 || !update.path("offset").asString("").isEmpty()) {
                    api.inlineResults(id, List.of());
                    return;
                }
                List<SoundCloudSearch.Track> tracks = lookup(user, id, term);
                if (id.equals(latest.get(user))) api.inlineResults(id, results(user, tracks));
            } catch (InterruptedException stopped) {
                Thread.currentThread().interrupt();
            } catch (IOException | RuntimeException e) {
                LOG.log(System.Logger.Level.DEBUG, "Inline query expired or rejected");
            } finally {
                latest.remove(user, id);
            }
        });
    }

    private List<SoundCloudSearch.Track> lookup(long user, String id, String term) throws InterruptedException {
        if (!slots.tryAcquire(1200, TimeUnit.MILLISECONDS)) return List.of();
        try {
            if (!id.equals(latest.get(user))) return List.of();
            var future = jobs.lookup(() -> id.equals(latest.get(user)) ? search.find(term)
                    : List.<SoundCloudSearch.Track>of());
            try {
                return future.get(7, TimeUnit.SECONDS);
            } finally {
                future.cancel(true);
            }
        } catch (ExecutionException | TimeoutException | RejectedExecutionException failed) {
            return List.of();
        } finally {
            slots.release();
        }
    }

    private synchronized List<Map<String,Object>> results(long user, List<SoundCloudSearch.Track> tracks) {
        List<Map<String,Object>> rows = new ArrayList<>();
        for (var track : tracks) {
            String id = UUID.randomUUID().toString();
            String file = audio.get(new Key(user, track.url()));
            if (track.downloadable() && file != null) {
                rows.add(Map.of("type", "audio", "id", id, "audio_file_id", file));
                continue;
            }
            boolean prepare = track.downloadable() && downloads.enabled();
            if (prepare) {
                if (choices.size() >= 1024) choices.remove(choices.keySet().iterator().next());
                choices.put(id, new Choice(user, track, System.nanoTime()));
            }
            var row = new HashMap<String,Object>();
            row.put("id", id);
            row.put("type", "article");
            row.put("title", track.title());
            String kind = text(prepare ? "sc.inline.audio" : "sc.inline.link");
            row.put("description", track.artist().isEmpty() ? kind : track.artist() + " · " + kind);
            if (!track.thumbnail().isEmpty()) row.put("thumbnail_url", track.thumbnail());
            row.put("input_message_content", Map.of("message_text", track.label() + "\n" + track.url()));
            // The keyboard makes Telegram include inline_message_id in chosen_inline_result.
            var button = Map.of("text", text("sc.inline.open"), "url", track.url().toString());
            row.put("reply_markup", Map.of("inline_keyboard", List.of(List.of(button))));
            rows.add(row);
        }
        return rows;
    }

    void chosen(long user, JsonNode update) {
        String message = update.path("inline_message_id").asString("");
        String id = update.path("result_id").asString("");
        Choice choice;
        synchronized (this) {
            choice = choices.get(id);
            if (message.isBlank() || choice == null || choice.user != user
                    || System.nanoTime() - choice.created > TimeUnit.MINUTES.toNanos(15)) return;
        }
        if (shared.check(user) != MessageBudget.Decision.ACCEPT) return;
        threads.execute(() -> {
            SharedRequests.Work work = null;
            try {
                work = shared.join(jobs, choice.track.url(), Format.MP3, user);
                while (true) {
                    switch (jobs.status(work.job).state()) {
                        case QUEUED, RUNNING -> Thread.sleep(250);
                        case FAILED -> { return; }
                        case READY -> {
                            api.inlineAudio(message, downloads.issue(work.job).url(), choice.track);
                            return;
                        }
                    }
                }
            } catch (InterruptedException stopped) {
                Thread.currentThread().interrupt();
            } catch (IOException | RuntimeException unavailable) {
                LOG.log(System.Logger.Level.DEBUG, "Inline audio unavailable, keeping SoundCloud link");
            } finally {
                if (work != null) shared.leave(work, user);
            }
        });
    }
}
