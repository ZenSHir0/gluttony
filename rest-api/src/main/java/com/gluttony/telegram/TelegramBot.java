package com.gluttony.telegram;

import com.gluttony.core.Format;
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
    private static final String HELP = """
            Пришли ссылку на публикацию отдельным сообщением.
            Для X покажу автора, текст и ссылку на пост. GIF придёт как MP4.
            Фото и видео из одного поста пришлю альбомом.
            Для выбора формата YouTube поставь /mp3 или /mp4 перед ссылкой.
            /id — показать твой Telegram ID.""";
    private final SharedRequests shared = new SharedRequests();
    private final boolean open;
    private final Semaphore uploads = new Semaphore(2, true);
    private final MessageBudget budget;
    private final Jobs jobs;
    private final long owner;
    private final TelegramApi api;
    private final PublicDownloads downloads;
    private final ExecutorService threads = Executors.newVirtualThreadPerTaskExecutor();
    private final Semaphore slots = new Semaphore(4);

    @Autowired
    public TelegramBot(Jobs jobs, @Value("${gluttony.telegram.owner:0}") long owner,
                       @Value("${gluttony.telegram.tokenfile:}") String tokenFile,
                       @Value("${gluttony.telegram.open:true}") boolean open,
                       PublicDownloads downloads, Mp3Encoder encoder) throws IOException {
        this(jobs, owner, connect(tokenFile, encoder.executable()), downloads, open);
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
        this.open = open;
        this.jobs = jobs;
        this.owner = owner;
        this.budget = new MessageBudget(owner > 0 ? 6 : 3, System::nanoTime);
        this.api = api;
        this.downloads = downloads;
    }

    @EventListener(ApplicationReadyEvent.class)
    public void start() {
        if (!open && owner <= 0) LOG.log(System.Logger.Level.WARNING, "Telegram setup mode: only /id is enabled");
        threads.submit(this::poll);
    }

    private void poll() {
        long offset = 0;
        while (!Thread.currentThread().isInterrupted() && !threads.isShutdown()) {
            try {
                for (JsonNode update : api.updates(offset)) {
                    offset = update.path("update_id").asLong() + 1;
                    try {
                        handle(update.path("message"));
                    } catch (IOException | RuntimeException failedReply) {
                        if (threads.isShutdown()) return;
                        LOG.log(System.Logger.Level.DEBUG, "Telegram reply failed");
                    }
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

    void handle(JsonNode message) throws IOException {
        var chat = message.path("chat");
        long id = chat.path("id").asLong(0);
        if (!"private".equals(chat.path("type").asString("")) || id <= 0 ||
                id != message.path("from").path("id").asLong(0) || message.path("from").path("is_bot").asBoolean(false) || (!open && owner > 0 && id != owner)) return;
        String text = message.path("text").asString("").strip();
        if (!open && owner <= 0 && !text.equals("/id")) return;
        var decision = open ? shared.check(id) : budget.take();
        if (decision != MessageBudget.Decision.ACCEPT) {
            if ((open || owner > 0) && decision == MessageBudget.Decision.WARN)
                api.text(id, "Слишком много сообщений. Лишние запросы пропущены. Повтори через несколько секунд.");
            return;
        }
        if (text.equals("/id")) {
            api.text(id, "Telegram ID " + id);
            return;
        }
        if (text.isEmpty() || text.equals("/start") || text.equals("/help")) {
            api.text(id, HELP);
            return;
        }
        if (!open && !slots.tryAcquire()) {
            api.text(id, "Уже выполняются четыре задачи. Попробуй позже.");
            return;
        }
        boolean scheduled = false;
        try {
            String[] parts = text.split("\\s+", 2);
            Format format = parts.length == 2 && parts[0].startsWith("/")
                    ? switch (parts[0]) {
                        case "/mp3" -> Format.MP3;
                        case "/mp4" -> Format.MP4;
                        default -> throw new IllegalArgumentException();
                    } : null;
            URI url = URI.create(format == null ? text : parts[1]);
            var work = open ? shared.join(jobs, url, format, id) : new SharedRequests.Work(jobs.submit(url, format).id());
            try {
                threads.submit(() -> deliver(work, id));
                scheduled = true;
            } finally {
                if (!scheduled && open) shared.leave(work, id);
            }
            if (!open) api.text(id, "Принял задачу " + work.job);
        } catch (IllegalArgumentException e) {
            api.text(id, "Ссылка или формат не поддерживается. /help");
        } catch (RejectedExecutionException e) {
            api.text(id, "Сервис занят. Попробуй позже.");
        } finally {
            if (!scheduled && !open) slots.release();
        }
    }

    private void deliver(SharedRequests.Work work, long chat) {
        UUID job = work.job;
        try {
            while (!threads.isShutdown()) {
                var status = jobs.status(job);
                switch (status.state()) {
                    case QUEUED, RUNNING -> Thread.sleep(1000);
                    case FAILED -> {
                        api.text(chat, switch (status.error()) {
                            case "TRACK_NOT_ALLOWED" -> "Нет отметки CC0 или Public Domain для загрузки со звуком.";
                            case "AUDIO_MISSING" -> "Не удалось прочитать аудиодорожку. Видео без звука не отправлено.";
                            case "REGION_BLOCKED" -> "Публикация недоступна в регионе сервера.";
                            case "LOW_DISK" -> "Мало места на сервере. Дождись очистки файлов.";
                            case "NO_MEDIA" -> "В публикации нет доступных вложений этого типа.";
                            case "LOOKUP_FAILED" -> "Не удалось получить данные публикации. Проверь ссылку и доступность поста.";
                            default -> "Задача " + job + " завершилась с ошибкой " + status.error();
                        });
                        return;
                    }
                    case READY -> {
                        var cards = TwitterCard.render(jobs.post(job));
                        work.delivery.lockInterruptibly();
                        try {
                            if (work.linkSize > 0) {
                                api.postCards(chat, cards);
                                sendLink(chat, job, work.linkSize);
                                return;
                            }
                            if (!work.cached.isEmpty()) {
                                if (cards.size() > 1 || !cards.isEmpty() && cards.getFirst().length() > 1024)
                                    api.postCards(chat, cards);
                                api.resend(chat, work.cached);
                                return;
                            }
                            uploads.acquire();
                            try {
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
                                    } else if (status.format() == Format.MP3 && Files.size(path) > 50_000_000L) {
                                        sendLink(chat, job, Files.size(path));
                                    } else {
                                        try {
                                            work.cached = api.upload(chat, path, status.format(), caption);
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
                        return;
                    }
                }
            }
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        } catch (IOException | NoSuchElementException e) {
            LOG.log(System.Logger.Level.WARNING, "Telegram delivery failed for job " + job);
            if (!threads.isShutdown()) {
                try {
                    api.text(chat, "Не удалось отправить все вложения. Попробуй позже.");
                } catch (IOException ignored) {
                    // The Telegram API may still be unavailable.
                }
            }
        } finally {
            if (open) shared.leave(work, chat);
            else slots.release();
        }
    }

    private void sendLink(long chat, UUID job, long size) throws IOException {
        if (!downloads.enabled()) {
            if (open) {
                api.text(chat, "Не удалось отправить файл в Telegram. Публичные ссылки отключены.");
                return;
            }
            api.text(chat, "Файл больше 50 МБ. Скачай через SSH-туннель до удаления файла.\n"
                    + "http://127.0.0.1:8080/api/v1/jobs/" + job + "/download");
            return;
        }
        var link = downloads.issue(job);
        long seconds = java.time.Duration.between(java.time.Instant.now(), link.expiresAt()).toSeconds();
        api.downloadButton(chat, "Файл готов · %.1f МБ\nСсылка действует ещё около %d мин."
                .formatted(size / 1_000_000.0, Math.max(1, (seconds + 59) / 60)), link.url());
    }

    public void close() {
        threads.shutdownNow();
        api.close();
        threads.close();
    }
}
