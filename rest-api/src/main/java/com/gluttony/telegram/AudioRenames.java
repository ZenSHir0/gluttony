package com.gluttony.telegram;

import com.gluttony.jobs.Jobs;
import java.io.IOException;
import java.util.*;
import java.util.concurrent.*;
import static com.gluttony.core.Messages.text;

final class AudioRenames {
    private record Message(long chat, long id) {}
    private record Pending(Message original, UUID job, long artistPrompt, long started, String artist, long artistReply, long titlePrompt) {}
    private final LinkedHashMap<Message, UUID> sent = new LinkedHashMap<>();
    private final LinkedHashMap<Long, Pending> waiting = new LinkedHashMap<>();
    private final Set<Message> sending = ConcurrentHashMap.newKeySet();
    private final Jobs jobs;
    private final TelegramApi api;

    AudioRenames(Jobs jobs, TelegramApi api) {
        this.jobs = jobs;
        this.api = api;
    }

    synchronized void remember(long chat, long message, UUID job) {
        if (message <= 0) return;
        sent.put(new Message(chat, message), job);
        if (sent.size() > 4096) sent.pollFirstEntry();
    }

    void begin(long chat, long message, String callback) throws IOException {
        var key = new Message(chat, message);
        UUID job;
        synchronized (this) { job = sent.get(key); }
        if (job == null || expired(job)) {
            api.answer(callback, text("rename.expired"));
            return;
        }
        if (sending.contains(key)) {
            api.answer(callback, text("busy"));
            return;
        }
        api.answer(callback, null);
        long prompt = api.text(chat, text("rename.artist"));
        waiting.put(chat, new Pending(key, job, prompt, System.nanoTime(), null, 0, 0));
        if (waiting.size() > 512) waiting.pollFirstEntry();
    }

    private boolean expired(UUID job) {
        try {
            return jobs.status(job).state() != Jobs.State.READY;
        } catch (NoSuchElementException e) {
            return true;
        }
    }

    void cancelPending(long chat) { waiting.remove(chat); }

    // Only the polling thread consumes chat input. Reuploads run on bounded delivery slots.
    boolean consume(long chat, long reply, String input, Semaphore uploads, ExecutorService executor) throws IOException {
        var pending = waiting.get(chat);
        if (pending == null) return false;
        if (input.equals("/cancel")) {
            waiting.remove(chat);
            api.text(chat, text("rename.cancelled"));
            return true;
        }
        if (input.startsWith("/") || input.matches("(?i)https?://.*")) {
            waiting.remove(chat);
            return false;
        }
        if (System.nanoTime() - pending.started() > TimeUnit.MINUTES.toNanos(5) || expired(pending.job())) {
            waiting.remove(chat);
            api.text(chat, text("rename.expired"));
            return true;
        }
        if (pending.artist() == null) {
            if (input.isBlank() || input.codePointCount(0, input.length()) > 256 || input.matches("(?s).*\\p{Cc}.*")) {
                api.text(chat, text("rename.invalidArtist"));
                return true;
            }
            long prompt = api.text(chat, text("rename.title"));
            waiting.put(chat, new Pending(pending.original(), pending.job(), pending.artistPrompt(),
                    System.nanoTime(), input, reply, prompt));
            return true;
        }
        String name = input.replaceFirst("(?i)[.]mp3$", "").strip();
        if (name.isBlank() || name.matches("[.]+") || name.getBytes(java.nio.charset.StandardCharsets.UTF_8).length > 220
                || name.matches("(?s).*[\\p{Cc}\\\\/:*?\"<>|].*")) {
            api.text(chat, text("rename.invalid"));
            return true;
        }
        if (!uploads.tryAcquire()) {
            api.text(chat, text("busy"));
            return true;
        }
        waiting.remove(chat);
        sending.add(pending.original());
        try {
            executor.execute(() -> {
                try {
                    replace(pending, name, reply);
                } finally {
                    sending.remove(pending.original());
                    uploads.release();
                }
            });
        } catch (RejectedExecutionException e) {
            sending.remove(pending.original());
            uploads.release();
            throw e;
        }
        return true;
    }

    private void replace(Pending pending, String name, long reply) {
        long chat = pending.original().chat();
        boolean[] delivered = {false};
        try {
            jobs.withFile(pending.job(), path -> {
                long message = api.renamed(chat, path, new com.gluttony.processing.AudioTags(name, pending.artist()));
                remember(chat, message, pending.job());
                delivered[0] = true;
            });
            for (long id : new long[]{pending.artistPrompt(), pending.artistReply(), pending.titlePrompt(), reply}) {
                try {
                    api.delete(chat, id);
                } catch (IOException ignored) {
                    // Cleanup is independent of deleting the original track.
                }
            }
            api.delete(chat, pending.original().id());
            synchronized (this) { sent.remove(pending.original()); }
        } catch (IOException | NoSuchElementException e) {
            try {
                api.text(chat, text(delivered[0] ? "rename.deleteFailed" : "rename.failed"));
            } catch (IOException ignored) {
                // Telegram may still be unavailable.
            }
        }
    }
}
