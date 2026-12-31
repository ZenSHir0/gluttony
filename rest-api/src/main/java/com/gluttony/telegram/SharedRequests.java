package com.gluttony.telegram;

import com.gluttony.core.Format;
import com.gluttony.jobs.Jobs;
import com.gluttony.media.CdnSource;
import java.net.URI;
import java.util.*;
import java.util.concurrent.*;
import java.util.concurrent.locks.ReentrantLock;

final class SharedRequests {
    static final class Duplicate extends RejectedExecutionException {}
    static final class ChatFull extends RejectedExecutionException {}
    private record Key(URI url, Format format, boolean direct) {}
    static final class Work {
        volatile UUID job;
        final Future<CdnSource.Media> remote;
        final boolean direct;
        final Format requested;
        final ReentrantLock delivery = new ReentrantLock(true);
        final Set<Long> waiting = new HashSet<>();
        List<TelegramApi.Batch> cached = List.of();
        final Map<String, List<TelegramApi.Batch>> parentMedia = new HashMap<>();
        long linkSize;
        long lastUse = System.nanoTime();

        Work(UUID job) {
            this.job = job;
            remote = null;
            direct = false;
            requested = null;
        }

        private Work(Future<CdnSource.Media> remote, Format requested, boolean direct) {
            this.remote = remote;
            this.requested = requested;
            this.direct = direct;
        }

        static Work start(Jobs jobs, URI url, Format format, boolean direct) {
            if ((format == null || format == Format.MP4) && jobs.extractorFor(url) instanceof CdnSource source)
                return new Work(jobs.lookup(() -> source.resolveMedia(url, format)), format, direct);
            if (direct) throw new IllegalArgumentException();
            return new Work(jobs.submit(url, format).id());
        }
    }

    private final Map<Key, Work> tasks = new HashMap<>();
    private final Map<Long, Integer> pending = new HashMap<>();
    private final Map<Long, MessageBudget> budgets = new LinkedHashMap<>(128, 0.75f, true);
    private int active;
    private int total;

    synchronized MessageBudget.Decision check(long chat) {
        if (budgets.size() >= 2048 && !budgets.containsKey(chat))
            budgets.remove(budgets.keySet().iterator().next());
        return budgets.computeIfAbsent(chat, id -> new MessageBudget(6, System::nanoTime)).take();
    }

    synchronized Work join(Jobs jobs, URI url, Format format, long chat) {
        return join(jobs, url, format, chat, false);
    }

    synchronized Work join(Jobs jobs, URI url, Format format, long chat, boolean direct) {
        long now = System.nanoTime();
        // MP3 jobs are checked against Jobs.status below. Keep their references until
        // expiry or eviction by the 128-entry limit, without extending file lifetimes.
        tasks.entrySet().removeIf(e -> e.getKey().format() != Format.MP3 && e.getValue().waiting.isEmpty()
                && now - e.getValue().lastUse > TimeUnit.MINUTES.toNanos(5));
        // Instagram ignores share parameters, including img_index, and fetches the whole post.
        if ("https".equalsIgnoreCase(url.getScheme()) && url.getRawUserInfo() == null && url.getPort() == -1
                && url.getHost() != null && url.getHost().matches("(?i)(?:www[.]|m[.])?instagram[.]com")
                && url.getRawPath().matches("/(?:[A-Za-z0-9._]+/)?(?:p|reels?)/[A-Za-z0-9_-]{1,28}/?")) {
            String[] parts = url.getRawPath().split("/");
            String kind = parts[parts.length - 2].equals("p") ? "p" : "reel";
            url = URI.create("https://www.instagram.com/" + kind + "/" + parts[parts.length - 1] + "/");
        }
        Key key = new Key(url, format, direct);
        Work work = tasks.get(key);
        if (work != null && work.waiting.contains(chat)) throw new Duplicate();
        if (pending.getOrDefault(chat, 0) >= 2) throw new ChatFull();
        if (total >= 512) throw new RejectedExecutionException();
        if (work != null && work.waiting.isEmpty()) {
            try {
                if (work.job == null ? work.cached.isEmpty() : jobs.status(work.job).state() != Jobs.State.READY) work = null;
            } catch (NoSuchElementException expired) {
                work = null;
            }
        }
        if (work == null || work.waiting.isEmpty()) {
            if (active >= 16) throw new RejectedExecutionException();
            if (work == null) {
                if (tasks.size() >= 128) {
                    var oldest = tasks.values().stream().filter(w -> w.waiting.isEmpty())
                            .min(Comparator.comparingLong(w -> w.lastUse)).orElseThrow();
                    tasks.values().remove(oldest);
                }
                work = Work.start(jobs, url, format, direct);
                tasks.put(key, work);
            }
            active++;
        }
        work.waiting.add(chat);
        pending.merge(chat, 1, Integer::sum);
        total++;
        return work;
    }

    synchronized void leave(Work work, long chat) {
        if (!work.waiting.remove(chat)) return;
        pending.computeIfPresent(chat, (id, count) -> count == 1 ? null : count - 1);
        total--;
        work.lastUse = System.nanoTime();
        if (work.waiting.isEmpty()) active--;
    }
}
