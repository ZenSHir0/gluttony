package com.gluttony.telegram;

import com.gluttony.core.Format;
import static com.gluttony.core.Messages.text;
import com.gluttony.jobs.Jobs;
import com.gluttony.PublicDownloads;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.boot.context.event.ApplicationReadyEvent;
import org.springframework.context.event.EventListener;
import org.springframework.stereotype.Component;
import tools.jackson.databind.JsonNode;

import java.io.IOException;
import java.net.URI;
import java.nio.file.Files;
import java.nio.file.Path;
import com.gluttony.processing.Mp3Encoder;
import java.util.NoSuchElementException;
import java.util.UUID;
import java.util.concurrent.*;

@Component
@ConditionalOnProperty(name = "gluttony.telegram.enabled", havingValue = "true")
public final class TelegramBot implements AutoCloseable {
    private static final System.Logger LOG = System.getLogger(TelegramBot.class.getName());
    private final SharedRequests shared = new SharedRequests();
    private final boolean open;
    private final Semaphore uploads = new Semaphore(2, true);
    private final MessageBudget budget;
    private final AudioRenames renames;
    private final Jobs jobs;
    private final long owner;
    @Value("${gluttony.gateway.socket:}")
    private String gatewaySocket = "";
    @Value("${gluttony.admin.id:0}")
    private long adminId;
    private volatile Thread gatewayReader;
    private final TelegramApi api;
    private final PublicDownloads downloads;
    private final ExecutorService threads = Executors.newVirtualThreadPerTaskExecutor();
    private final Semaphore slots = new Semaphore(4);
    private final SoundCloudSearch search;
    private final MusicPlaylists playlists;
    private final InlineSearch inline;

    @Autowired
    public TelegramBot(Jobs jobs, @Value("${gluttony.telegram.owner:0}") long owner,
                       @Value("${gluttony.telegram.tokenfile:}") String tokenFile,
                       @Value("${gluttony.telegram.open:true}") boolean open,
                       PublicDownloads downloads, Mp3Encoder encoder, com.gluttony.media.YtDlpRunner runner,
                       SearchWorker worker, @Value("${gluttony.search.index:}") String directory,
                       @Value("${gluttony.search.cachechat:0}") long cacheChat) throws IOException {
        this(jobs, owner, connect(tokenFile, encoder.executable()), downloads, open, runner, worker, directory, cacheChat);
    }

    private static TelegramApi connect(String file, String ffmpeg) throws IOException {
        Path path = file.isBlank() ? Path.of(System.getenv().getOrDefault("CREDENTIALS_DIRECTORY", "/etc/gluttony"),
                "telegram.token") : Path.of(file);
        String token = Files.readString(path).strip();
        if (!token.matches("[0-9]+:[A-Za-z0-9_-]+")) throw new IOException("Invalid Telegram token file");
        return new TelegramApi(URI.create("https://api.telegram.org/bot" + token + "/"), ffmpeg);
    }

    TelegramBot(Jobs jobs, long owner, TelegramApi api, PublicDownloads downloads) {
        this(jobs, owner, api, downloads, false);
    }

    TelegramBot(Jobs jobs, long owner, TelegramApi api, PublicDownloads downloads, boolean open) {
        this(jobs, owner, api, downloads, open, null);
    }

    TelegramBot(Jobs jobs, long owner, TelegramApi api, PublicDownloads downloads, boolean open,
                com.gluttony.media.YtDlpRunner runner) {
        this(jobs, owner, api, downloads, open, runner, null, "", 0);
    }

    TelegramBot(Jobs jobs, long owner, TelegramApi api, PublicDownloads downloads, boolean open,
                com.gluttony.media.YtDlpRunner runner, SearchWorker worker, String directory, long cacheChat) {
        this.search = new SoundCloudSearch(runner, jobs, api, worker, TrackIndex.open(directory, api.botId()));
        this.playlists = new MusicPlaylists(jobs, api, runner);
        this.inline = new InlineSearch(search, jobs, api, downloads, shared, threads, cacheChat);
        this.open = open;
        this.renames = new AudioRenames(jobs, api);
        this.jobs = jobs;
        this.owner = owner;
        this.budget = new MessageBudget(owner > 0 ? 6 : 3, System::nanoTime);
        this.api = api;
        this.downloads = downloads;
    }

    @EventListener(ApplicationReadyEvent.class)
    public void start() {
        search.warmUp();
        threads.submit(() -> {
            try {
                api.registerCommands(!gatewaySocket.isBlank(), adminId, !open && owner <= 0);
            } catch (IOException | RuntimeException e) {
                LOG.log(System.Logger.Level.WARNING, "Could not register Telegram commands");
            }
        });
        if (!open && owner <= 0) LOG.log(System.Logger.Level.WARNING, "Telegram setup mode: only /id is enabled");
        if (gatewaySocket.isBlank()) threads.submit(this::poll);
        // Java 21 can pin the only virtual-thread carrier while reading an idle Unix socket.
        else gatewayReader = Thread.ofPlatform().daemon().name("telegram-gateway").start(this::listenToGateway);
    }

    private void listenToGateway() {
        var json = new tools.jackson.databind.ObjectMapper();
        while (!threads.isShutdown()) {
            try (var socket = java.nio.channels.SocketChannel.open(java.net.StandardProtocolFamily.UNIX)) {
                socket.connect(java.net.UnixDomainSocketAddress.of(gatewaySocket));
                var reader = new java.io.BufferedReader(java.nio.channels.Channels.newReader(socket,
                        java.nio.charset.StandardCharsets.UTF_8));
                for (String line; !threads.isShutdown() && (line = reader.readLine()) != null;) {
                    dispatch(json.readTree(line));
                }
            } catch (IOException | RuntimeException e) {
                if (threads.isShutdown()) return;
                LOG.log(System.Logger.Level.DEBUG, "Waiting for Telegram gateway");
            }
            try {
                Thread.sleep(1000);
            } catch (InterruptedException stopped) {
                Thread.currentThread().interrupt();
                return;
            }
        }
    }

    void dispatch(JsonNode update) {
        try {
            if (update.has("inline_query")) {
                var event = update.path("inline_query");
                long user = event.path("from").path("id").asLong(0);
                if (user <= 0 || (!open && user != owner) || event.path("from").path("is_bot").asBoolean(false)) return;
                inline.query(user, event);
            } else if (update.has("callback_query")) callback(update.path("callback_query"));
            else handle(update.path("message"));
        } catch (IOException | RuntimeException failedReply) {
            LOG.log(System.Logger.Level.DEBUG, "Telegram reply failed");
        }
    }

    private void poll() {
        long offset = 0;
        while (!Thread.currentThread().isInterrupted() && !threads.isShutdown()) {
            try {
                for (JsonNode update : api.updates(offset)) {
                    offset = update.path("update_id").asLong() + 1;
                    dispatch(update);
                }
            } catch (IOException | RuntimeException e) {
                if (threads.isShutdown()) return;
                // HTTP exceptions can include the token in the request URI.
                LOG.log(System.Logger.Level.WARNING, "Telegram polling failed. Check token, network and webhook settings.");
                try {
                    Thread.sleep(10000);
                } catch (InterruptedException stopped) {
                    return;
                }
            }
        }
    }

    void callback(JsonNode query) throws IOException {
        var message = query.path("message");
        var chat = message.path("chat");
        var sender = query.path("from");
        long id = chat.path("id").asLong(0);
        long number = message.path("message_id").asLong(0);
        String callbackId = query.path("id").asString("");
        if (callbackId.isBlank() || number <= 0 || id <= 0 || !"private".equals(chat.path("type").asString(""))
                || id != sender.path("id").asLong(0) || sender.path("is_bot").asBoolean(false)
                || (!open && owner != id)) return;
        var decision = open ? shared.check(id) : budget.take();
        if (decision != MessageBudget.Decision.ACCEPT) {
            if (decision == MessageBudget.Decision.WARN) api.answer(callbackId, text("limit"));
            return;
        }
        String data = query.path("data").asString("");
        if (data.startsWith("sc:")) {
            URI track = search.resolve(id, data);
            api.answer(callbackId, track == null ? text("sc.expired") : null);
            if (track != null) {
                renames.cancelPending(id);
                schedule(id, track, Format.MP3);
            }
            return;
        }
        if (data.equals("rename")) {
            renames.begin(id, number, callbackId);
            return;
        }
        if (!data.startsWith("menu:") || !BotMenu.known(data.substring(5))) {
            api.answer(callbackId, text("menu.unknown"));
            return;
        }
        api.answer(callbackId, null);
        api.menu(id, number, data.substring(5), sender.path("first_name").asString(""));
    }

    private static final java.util.regex.Pattern LINK = java.util.regex.Pattern.compile(
            "(?iU)https://[^\\s<>«»“”\"\\[\\]{}()\\p{So}\\p{Cf}]++");

    private URI firstLink(JsonNode message, String raw, Format format) {
        var links = new java.util.TreeMap<Integer, String>();
        var matcher = LINK.matcher(raw);
        while (matcher.find()) {
            links.put(matcher.start(), matcher.group().replaceFirst("[.,!?:;…]+$", ""));
        }
        // Telegram offsets are UTF-16 indices, as in Java strings.
        for (var entity : message.path(message.has("text") ? "entities" : "caption_entities")) {
            int start = entity.path("offset").asInt(-1);
            int length = entity.path("length").asInt(0);
            if (start < 0 || length <= 0 || length > raw.length() - start) continue;
            switch (entity.path("type").asString("")) {
                case "text_link" -> links.put(start, entity.path("url").asString(""));
                case "url" -> links.put(start, raw.substring(start, start + length));
            }
        }
        for (String candidate : links.values()) {
            try {
                URI url = URI.create(candidate);
                if (format == Format.MP3 && MusicPlaylists.playlistId(url) != null) return url;
                if (jobs.supports(url, format)) return url;
            } catch (IllegalArgumentException ignored) {
                // A malformed URL must not hide a later supported one.
            }
        }
        return null;
    }

    void handle(JsonNode message) throws IOException {
        var chat = message.path("chat");
        long id = chat.path("id").asLong(0);
        if (!"private".equals(chat.path("type").asString("")) || id <= 0 ||
                id != message.path("from").path("id").asLong(0) || message.path("from").path("is_bot").asBoolean(false) || (!open && owner > 0 && id != owner)) return;
        String raw = message.path("text").asString(message.path("caption").asString(""));
        String text = raw.strip();
        if (!open && owner <= 0 && !text.equals("/id")) return;
        var decision = open ? shared.check(id) : budget.take();
        if (decision != MessageBudget.Decision.ACCEPT) {
            if ((open || owner > 0) && decision == MessageBudget.Decision.WARN)
                api.text(id, text("limit"));
            return;
        }
        String command = text.split("(?U)\\s+", 2)[0];
        if (command.matches("(?i)/scsearch(?:@[a-z0-9_]+)?")) {
            renames.cancelPending(id);
            search.start(id, text.substring(command.length()).strip(), threads);
            return;
        }
        Format format = switch (command) {
            case "/mp3" -> Format.MP3;
            case "/mp4" -> Format.MP4;
            default -> null;
        };
        URI url = command.equals("/zip") || command.equals("/json") ? null : firstLink(message, raw, format);
        if (url != null) renames.cancelPending(id);
        if (url == null && renames.consume(id, message.path("message_id").asLong(0), text, uploads, threads)) return;
        if (text.equals("/cancel") && playlists.cancel(id)) {
            api.text(id, text("playlist.stopping"));
            return;
        }
        if (format == Format.MP3 && url != null && MusicPlaylists.playlistId(url) != null) {
            playlists.start(id, MusicPlaylists.playlistId(url), threads, this::playlistTrack);
            return;
        }
        if (text.equals("/mp3") || text.equals("/mp4") || text.equals("/cancel")) {
            api.text(id, text("command." + text.substring(1) + (text.equals("/cancel") ? ".idle" : ".usage")));
            return;
        }
        if (text.equals("/start scsearch")) {
            api.text(id, text("sc.usage"));
            return;
        }
        if (text.equals("/id")) {
            api.text(id, text("user.id").replace("{id}", Long.toString(id)));
            return;
        }
        if (url == null && (text.isEmpty() || text.equals("/start") || text.startsWith("/start ") || text.equals("/menu") || text.equals("/help"))) {
            api.menu(id, 0, text.equals("/help") ? "help" : "home", message.path("from").path("first_name").asString(""));
            return;
        }
        boolean direct = command.equalsIgnoreCase("/direct");
        if (direct && (url == null || !(jobs.extractorFor(url) instanceof com.gluttony.media.CdnSource))) {
            api.text(id, text("direct.usage"));
            return;
        }
        schedule(id, url, format, direct);
    }

    private void schedule(long id, URI url, Format format) throws IOException {
        schedule(id, url, format, false);
    }

    private void schedule(long id, URI url, Format format, boolean direct) throws IOException {
        if (!open && !slots.tryAcquire()) {
            api.text(id, text("busy"));
            return;
        }
        boolean scheduled = false;
        try {
            if (url == null) throw new IllegalArgumentException("No supported link");
            var work = open ? shared.join(jobs, url, format, id, direct) : SharedRequests.Work.start(jobs, url, format, direct);
            try {
                threads.submit(() -> deliver(work, id, url, false));
                scheduled = true;
            } finally {
                if (!scheduled && open) shared.leave(work, id);
            }
        } catch (IllegalArgumentException e) {
            api.text(id, text("invalid"));
        } catch (SharedRequests.Duplicate e) {
            api.text(id, text("busy.duplicate"));
        } catch (SharedRequests.ChatFull e) {
            api.text(id, text("busy.chat"));
        } catch (RejectedExecutionException e) {
            api.text(id, text("busy"));
        } finally {
            if (!scheduled && !open) slots.release();
        }
    }

    private boolean playlistTrack(long chat, URI url) {
        if (!open && !slots.tryAcquire()) throw new RejectedExecutionException();
        SharedRequests.Work work;
        try {
            work = open ? shared.join(jobs, url, Format.MP3, chat)
                    : new SharedRequests.Work(jobs.submit(url, Format.MP3).id());
        } catch (RuntimeException e) {
            if (!open) slots.release();
            throw e;
        }
        return deliver(work, chat, url, true);
    }

    // Hold the delivery lock only for one Telegram request or for starting a shared local fallback.
    private boolean tryRemote(SharedRequests.Work work, long chat, URI url) throws IOException, InterruptedException {
        com.gluttony.media.CdnSource.Media media = null;
        try {
            media = work.remote.get();
        } catch (ExecutionException unavailable) {
            LOG.log(System.Logger.Level.INFO, "cdn lookup failed: " + unavailable.getCause().getClass().getSimpleName());
        }
        if (work.direct) {
            if (media == null || media.files().isEmpty()
                    || media.files().stream().anyMatch(a -> a.url().toASCIIString().length() > 3950)) {
                api.text(chat, text("direct.missing"));
            } else {
                api.directLinks(chat, media.files());
            }
            return true;
        }
        work.delivery.lockInterruptibly();
        try {
            if (work.job != null) return false;
            if (!work.cached.isEmpty()) {
                api.resend(chat, work.cached);
                return true;
            }
            if (media != null && !media.thread() && !media.files().isEmpty() && media.files().size() <= 10
                    && (media.files().size() == 1 || media.files().stream().noneMatch(a -> a.animation()))) {
                var cards = TwitterCard.render(media.post());
                if (cards.isEmpty() || cards.size() == 1 && cards.getFirst().length() <= 1024) {
                    uploads.acquire();
                    try {
                        var sent = api.remote(chat, media.files(), cards.isEmpty() ? null : cards.getFirst());
                        if (!sent.files().isEmpty()) work.cached = java.util.List.of(sent);
                        LOG.log(System.Logger.Level.INFO, "cdn delivery=telegram count=" + media.files().size());
                        return true;
                    } catch (IOException rejected) {
                        if (threads.isShutdown() || Thread.currentThread().isInterrupted()) throw rejected;
                        LOG.log(System.Logger.Level.INFO, "cdn delivery=local reason=telegram-fetch-failed");
                    } finally {
                        uploads.release();
                    }
                }
            }
            work.job = jobs.submit(url, work.requested).id();
            return false;
        } finally {
            work.delivery.unlock();
        }
    }

    private boolean deliver(SharedRequests.Work work, long chat, URI url, boolean playlist) {
        boolean youtube = url.getHost().matches("(?i)(?:(?:www|m|music)[.])?youtube[.]com|youtu[.]be");
        long started = System.nanoTime();
        long notice = 0;
        try {
            try {
                if (!playlist) notice = api.text(chat, text("accepted"));
            } catch (IOException | RuntimeException ignored) {
                // A failed progress notice should not cancel delivery.
            }
            if (work.remote != null && tryRemote(work, chat, url)) return true;
            UUID job = work.job;
            LOG.log(System.Logger.Level.INFO, "timing job=" + job + " stage=delivery-start");
            while (!threads.isShutdown()) {
                var status = jobs.status(job);
                switch (status.state()) {
                    case QUEUED, RUNNING -> Thread.sleep(250);
                    case FAILED -> {
                        if (playlist && "BUSY".equals(status.error())) throw new RejectedExecutionException();
                        if (playlist) return false;
                        api.text(chat, text("BUSY".equals(status.error()) ? "busy" : "error." + status.error()));
                        return false;
                    }
                    case READY -> {
                        long ready = System.nanoTime();
                        var post = jobs.post(job);
                        var cards = TwitterCard.render(post);
                        work.delivery.lockInterruptibly();
                        try {
                            if (post != null && (post.partial() || !post.parents().isEmpty()))
                                sendParents(chat, work, post);
                            if (work.linkSize > 0) {
                                api.postCards(chat, cards);
                                sendLink(chat, job, work.linkSize);
                                return downloads.enabled();
                            }
                            if (!work.cached.isEmpty()) {
                                if (cards.size() > 1 || !cards.isEmpty() && cards.getFirst().length() > 1024)
                                    api.postCards(chat, cards);
                                renames.remember(chat, api.resend(chat, work.cached), job);
                                inline.remember(chat, url, work.cached);
                                return true;
                            }
                            uploads.acquire();
                            try {
                                LOG.log(System.Logger.Level.INFO, "timing job=" + job
                                        + " deliveryQueueMs=" + (System.nanoTime() - ready) / 1_000_000);
                                jobs.withFile(job, path -> {
                                    String caption = status.format() != Format.TXT && cards.size() == 1
                                            && cards.getFirst().length() <= 1024 ? cards.getFirst() : null;
                                    if (caption == null) api.postCards(chat, cards);
                                    if (status.format() == Format.TXT) {
                                        if (cards.isEmpty()) api.text(chat, Files.readString(path));
                                    } else if (status.format() == Format.ZIP) {
                                        work.cached = api.album(chat, path, caption);
                                    } else if (status.format() != Format.MP3 && status.format() != Format.MP4) {
                                        throw new IOException("Unexpected Telegram format");
                                    } else if (youtube && status.format() == Format.MP4 && downloads.enabled()
                                            && Files.size(path) > 49_000_000L) {
                                        work.linkSize = Files.size(path);
                                        sendLink(chat, job, work.linkSize);
                                    } else if (status.format() == Format.MP3 && Files.size(path) > 50_000_000L) {
                                        if (playlist && !downloads.enabled()) throw new IOException("Too large");
                                        sendLink(chat, job, Files.size(path));
                                    } else {
                                        try {
                                            work.cached = api.upload(chat, path, status.format(), caption);
                                            if (status.format() == Format.MP3 && !work.cached.isEmpty()) {
                                                renames.remember(chat, work.cached.getFirst().messageId(), job);
                                                inline.remember(chat, url, work.cached);
                                                search.rememberUpload(url, path, work.cached);
                                            }
                                        } catch (IOException e) {
                                            if (!downloads.enabled() || threads.isShutdown()) throw e;
                                            if (caption != null) api.postCards(chat, cards);
                                            work.linkSize = Files.size(path);
                                            sendLink(chat, job, work.linkSize);
                                        }
                                    }
                                });
                            } finally {
                                uploads.release();
                            }
                        } finally {
                            work.delivery.unlock();
                        }
                        return true;
                    }
                }
            }
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        } catch (RejectedExecutionException busy) {
            if (playlist) throw busy;
            try { api.text(chat, text("busy")); } catch (IOException ignored) {}
        } catch (IOException | NoSuchElementException e) {
            LOG.log(System.Logger.Level.WARNING, "Telegram delivery failed for job " + work.job);
            if (!playlist && !threads.isShutdown()) {
                try {
                    api.text(chat, text("delivery"));
                } catch (IOException ignored) {
                    // The Telegram API may still be unavailable.
                }
            }
        } finally {
            if (open) shared.leave(work, chat);
            else slots.release();
            try {
                LOG.log(System.Logger.Level.INFO, "timing job=" + work.job
                        + " totalMs=" + (System.nanoTime() - started) / 1_000_000);
                api.delete(chat, notice);
            } catch (IOException | RuntimeException ignored) {
                LOG.log(System.Logger.Level.DEBUG, "Could not remove progress notice");
            }
        }
        return false;
    }

    private void sendParents(long chat, SharedRequests.Work work, com.gluttony.core.Extractor.Post post)
            throws IOException, InterruptedException {
        if (post.partial()) api.text(chat, text("twitter.partial"));
        var parents = post.parents();
        for (int i = 0; i < parents.size(); i++) {
            var part = parents.get(i);
            var cards = TwitterCard.render(part.post(), i, parents.size() + 1,
                    i == 0 ? null : parents.get(i - 1).post());
            String caption = part.format() != Format.TXT && cards.size() == 1
                    && cards.getFirst().length() <= 1024 ? cards.getFirst() : null;
            if (caption == null) api.postCards(chat, cards);
            if (part.format() == Format.TXT) continue;
            var cached = work.parentMedia.get(part.post().id());
            try {
                if (cached != null) {
                    api.resend(chat, cached);
                    continue;
                }
                uploads.acquire();
                try {
                    jobs.withFile(work.job, ignored -> {
                        var sent = part.format() == Format.ZIP ? api.album(chat, part.file(), caption)
                                : api.upload(chat, part.file(), part.format(), caption);
                        if (!sent.isEmpty()) work.parentMedia.put(part.post().id(), sent);
                    });
                } finally {
                    uploads.release();
                }
            } catch (IOException missing) {
                if (caption != null) api.postCards(chat, cards);
                api.text(chat, text("twitter.missing"));
            }
        }
    }

    private void sendLink(long chat, UUID job, long size) throws IOException {
        if (!downloads.enabled()) {
            api.text(chat, text("tooLarge"));
            return;
        }
        var link = downloads.issue(job);
        long seconds = java.time.Duration.between(java.time.Instant.now(), link.expiresAt()).toSeconds();
        boolean video = jobs.status(job).format() == Format.MP4;
        api.downloadButton(chat, text(video ? "download.video" : "download.ready")
                .replace("{size}", String.format(java.util.Locale.ROOT, "%.1f", size / 1_000_000.0))
                .replace("{minutes}", Long.toString(Math.max(1, (seconds + 59) / 60))), link.url(), video);
    }

    public void close() {
        threads.shutdownNow();
        if (gatewayReader != null) gatewayReader.interrupt();
        api.close();
        threads.close();
        if (search.index != null) search.index.close();
    }
}
