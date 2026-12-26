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
            /vk_login — подключить VK ID. /vk_music и /vk_playlists — проверить библиотеку.\n            /vk_status — статус. /vk_logout — выйти.
            /id — показать твой Telegram ID.""";
    private final VkLogin vk;
    private final Jobs jobs;
    private final long owner;
    private final TelegramApi api;
    private final PublicDownloads downloads;
    private final ExecutorService threads = Executors.newVirtualThreadPerTaskExecutor();
    private final Semaphore slots = new Semaphore(4);

    @Autowired
    public TelegramBot(Jobs jobs, @Value("${gluttony.telegram.owner:0}") long owner,
                       @Value("${gluttony.telegram.tokenfile:}") String tokenFile,
                       PublicDownloads downloads, Mp3Encoder encoder, VkLogin vk) throws IOException {
        this(jobs, owner, connect(tokenFile, encoder.executable()), downloads, vk);
    }

    private static TelegramApi connect(String file, String ffmpeg) throws IOException {
        Path path = file.isBlank() ? Path.of(System.getenv().getOrDefault("CREDENTIALS_DIRECTORY", "/etc/gluttony"),
                "telegram.token") : Path.of(file);
        String token = Files.readString(path).strip();
        if (!token.matches("[0-9]+:[A-Za-z0-9_-]+")) throw new IOException("Invalid Telegram token file");
        return new TelegramApi(URI.create("https://api.telegram.org/bot" + token + "/"), ffmpeg);
    }

    TelegramBot(Jobs jobs, long owner, TelegramApi api, PublicDownloads downloads) {
        this(jobs, owner, api, downloads, new VkLogin("", ""));
    }

    TelegramBot(Jobs jobs, long owner, TelegramApi api, PublicDownloads downloads, VkLogin vk) {
        this.vk = vk;
        this.jobs = jobs;
        this.owner = owner;
        this.api = api;
        this.downloads = downloads;
    }

    @EventListener(ApplicationReadyEvent.class)
    public void start() {
        if (owner <= 0) LOG.log(System.Logger.Level.WARNING, "Telegram setup mode: only /id is enabled");
        threads.submit(this::poll);
    }

    private void poll() {
        long offset = 0;
        while (!Thread.currentThread().isInterrupted() && !threads.isShutdown()) {
            try {
                for (JsonNode update : api.updates(offset)) {
                    offset = update.path("update_id").asLong() + 1;
                    handle(update.path("message"));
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
                id != message.path("from").path("id").asLong(0) || (owner > 0 && id != owner)) return;
        String text = message.path("text").asString("").strip();
        if (text.equals("/id")) {
            api.text(id, "Telegram ID " + id);
            return;
        }
        if (owner <= 0) return;
        if (text.isEmpty() || text.equals("/start") || text.equals("/help")) {
            api.text(id, HELP);
            return;
        }
        if (text.startsWith("/vk_")) {
            try {
                if (text.equals("/vk_login")) {
                    String url = vk.begin();
                    if (url == null) api.text(id, "Укажи GLUTTONY_VK_APPID в /etc/gluttony/gluttony.env и перезапусти службу.");
                    else api.loginQr(id, url);
                } else {
                    api.text(id, vk.command(text));
                }
            } catch (IOException | RuntimeException e) {
                api.text(id, "Не удалось выполнить запрос VK. Если вход прервался, начни с /vk_login.");
            }
            return;
        }
        if (!slots.tryAcquire()) {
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
            UUID job = jobs.submit(url, format).id();
            threads.submit(() -> deliver(job));
            scheduled = true;
            api.text(id, "Принял задачу " + job);
        } catch (IllegalArgumentException e) {
            api.text(id, "Ссылка или формат не поддерживается. /help");
        } catch (RejectedExecutionException e) {
            api.text(id, "Очередь заполнена. Попробуй позже.");
        } finally {
            if (!scheduled) slots.release();
        }
    }

    private void deliver(UUID job) {
        try {
            while (!threads.isShutdown()) {
                var status = jobs.status(job);
                switch (status.state()) {
                    case QUEUED, RUNNING -> Thread.sleep(1000);
                    case FAILED -> {
                        api.text(owner, switch (status.error()) {
                            case "TRACK_NOT_ALLOWED" -> "Нет отметки CC0 или Public Domain для загрузки со звуком.";
                            case "AUDIO_MISSING" -> "Не удалось прочитать аудиодорожку. Видео без звука не отправлено.";
                            case "REGION_BLOCKED" -> "Публикация недоступна в регионе сервера.";
                            case "NO_MEDIA" -> "В публикации нет доступных вложений этого типа.";
                            case "LOOKUP_FAILED" -> "Не удалось получить данные публикации. Проверь ссылку и доступность поста.";
                            default -> "Задача " + job + " завершилась с ошибкой " + status.error();
                        });
                        return;
                    }
                    case READY -> {
                        var cards = TwitterCard.render(jobs.post(job));
                        jobs.withFile(job, path -> {
                            String caption = status.format() != Format.TXT && cards.size() == 1
                                    && cards.getFirst().length() <= 1024 ? cards.getFirst() : null;
                            if (caption == null) api.postCards(owner, cards);
                            if (status.format() == Format.TXT) {
                                if (cards.isEmpty()) api.text(owner, Files.readString(path));
                            } else if (status.format() == Format.ZIP) {
                                api.album(owner, path, caption);
                            } else if (status.format() != Format.MP3 && status.format() != Format.MP4) {
                                throw new IOException("Unexpected Telegram format");
                            } else if (status.format() == Format.MP3 && Files.size(path) > 50_000_000L) {
                                sendLink(job, Files.size(path));
                            } else {
                                try {
                                    api.upload(owner, path, status.format(), caption);
                                } catch (IOException e) {
                                    if (!downloads.enabled() || threads.isShutdown()) throw e;
                                    if (caption != null) api.postCards(owner, cards);
                                    sendLink(job, Files.size(path));
                                }
                            }
                        });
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
                    api.text(owner, "Не удалось отправить все вложения. Попробуй позже.");
                } catch (IOException ignored) {
                    // The Telegram API may still be unavailable.
                }
            }
        } finally {
            slots.release();
        }
    }

    private void sendLink(UUID job, long size) throws IOException {
        if (!downloads.enabled()) {
            api.text(owner, "Файл больше 50 МБ. Скачай через SSH-туннель до удаления файла.\n"
                    + "http://127.0.0.1:8080/api/v1/jobs/" + job + "/download");
            return;
        }
        var link = downloads.issue(job);
        long seconds = java.time.Duration.between(java.time.Instant.now(), link.expiresAt()).toSeconds();
        api.downloadButton(owner, "Файл готов · %.1f МБ\nСсылка действует ещё около %d мин."
                .formatted(size / 1_000_000.0, Math.max(1, (seconds + 59) / 60)), link.url());
    }

    public void close() {
        threads.shutdownNow();
        api.close();
        threads.close();
    }
}
