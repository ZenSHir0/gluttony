package com.gluttony.telegram;

import com.gluttony.core.Extractor;
import com.gluttony.PublicDownloads;
import com.gluttony.core.ExtractorRegistry;
import com.gluttony.core.Format;
import com.gluttony.jobs.Jobs;
import com.gluttony.processing.Mp3Encoder;
import com.gluttony.storage.TempStorage;
import com.gluttony.twitter.TwitterArchive;
import com.gluttony.twitter.TwitterExtractor;
import com.sun.net.httpserver.HttpServer;
import org.junit.jupiter.api.*;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

import java.io.IOException;
import java.net.InetSocketAddress;
import java.net.URI;
import java.nio.file.*;
import java.time.Duration;
import java.util.List;
import java.util.concurrent.*;

import static org.junit.jupiter.api.Assertions.*;

class TelegramBotTest {
    private final ObjectMapper json = new ObjectMapper();
    private final BlockingQueue<String> requests = new LinkedBlockingQueue<>();
    private HttpServer server;
    private Jobs jobs;
    private TempStorage storage;

    @BeforeEach
    void start() throws IOException {
        server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/botTEST/", exchange -> {
            try (exchange) {
                String path = exchange.getRequestURI().getPath();
                String body = new String(exchange.getRequestBody().readAllBytes());
                requests.add(path + " " + body);
                byte[] response = "{\"ok\":true,\"result\":[]}".getBytes();
                exchange.sendResponseHeaders(200, response.length);
                exchange.getResponseBody().write(response);
            }
        });
        server.start();
        storage = new TempStorage();
        Extractor fixture = new Extractor() {
            public boolean supports(URI url) { return url.getHost().equals("fixture.test"); }
            public Format defaultFormat() { return Format.ZIP; }
            public Path extract(URI url, Path dir, Format format) throws IOException {
                Path file = Files.writeString(dir.resolve("result.zip"), "test-content");
                if (url.getPath().equals("/big")) {
                    try (var out = new java.io.RandomAccessFile(file.toFile(), "rw")) {
                        out.setLength(50_000_001);
                    }
                }
                return file;
            }
        };
        TwitterArchive archive = new TwitterArchive(uri -> new java.io.ByteArrayInputStream(switch (uri.getPath()) {
            case "/status/1" -> """
                    {"tweet":{"id":"1","text":"Привет из X"}}
                    """.getBytes();
            case "/status/2" -> """
                    {"tweet":{"id":"2","text":"Моя GIF","media":{"all":[
                     {"type":"video","url":"https://video.twimg.com/tweet_video/demo.mp4"}]}}}
                    """.getBytes();
            case "/tweet_video/demo.mp4" -> "0000ftypisom".getBytes();
            default -> throw new IOException("Unexpected path");
        }));
        var twitter = new TwitterExtractor((dir, args, phase) -> fail(), "unused", (url, file) -> fail(), archive);
        jobs = new Jobs(new ExtractorRegistry(List.of(fixture, twitter)), new Mp3Encoder("unused"),
                storage, 1, Duration.ofMinutes(5));
    }

    @AfterEach
    void close() throws IOException {
        server.stop(0);
        jobs.close();
        storage.close();
    }

    private TelegramApi api() {
        return new TelegramApi(URI.create("http://127.0.0.1:" + server.getAddress().getPort() + "/botTEST/"));
    }

    private JsonNode message(long id, String type, String text) {
        return json.createObjectNode().put("text", text)
                .set("chat", json.createObjectNode().put("id", id).put("type", type))
                .set("from", json.createObjectNode().put("id", id));
    }

    @Test
    void privateOwnerOnlyAndSetupMode() throws Exception {
        try (var bot = new TelegramBot(jobs, 0, api(), new PublicDownloads(jobs, ""))) {
            bot.handle(message(42, "private", "https://fixture.test/post"));
            bot.handle(message(42, "private", "/id"));
            assertTrue(requests.remove().contains("Telegram ID 42"));
        }
        try (var bot = new TelegramBot(jobs, 42, api(), new PublicDownloads(jobs, ""))) {
            bot.handle(message(43, "private", "/start"));
            bot.handle(message(42, "group", "/start"));
            assertTrue(requests.isEmpty());
            bot.handle(message(42, "private", "/start"));
            assertTrue(requests.remove().contains("/zip"));
        }
    }

    @Test
    void twitterPostUsesChatTextAndGifUsesVideo() throws Exception {
        try (var bot = new TelegramBot(jobs, 42, api(), new PublicDownloads(jobs, ""))) {
            bot.handle(message(42, "private", "https://x.com/test/status/1"));
            String post = requests.poll(5, TimeUnit.SECONDS) + requests.poll(5, TimeUnit.SECONDS);
            assertTrue(post.contains("Привет из X"));
            assertFalse(post.contains("sendDocument"));
            bot.handle(message(42, "private", "https://twitter.com/test/status/2"));
            String gif = requests.poll(5, TimeUnit.SECONDS) + requests.poll(5, TimeUnit.SECONDS)
                    + requests.poll(5, TimeUnit.SECONDS);
            assertTrue(gif.contains("sendVideo") && gif.contains("ftypisom") && gif.contains("Моя GIF"));
            assertFalse(gif.contains("sendDocument"));
        }
    }

    @Test
    void deliversZipAndKeepsLargeFileLocal() throws Exception {
        try (var bot = new TelegramBot(jobs, 42, api(), new PublicDownloads(jobs, "https://ruccola.site"))) {
            bot.handle(message(42, "private", "/zip https://fixture.test/post"));
            String sent = requests.poll(5, TimeUnit.SECONDS) + requests.poll(5, TimeUnit.SECONDS);
            assertTrue(sent.contains("sendDocument") && sent.contains("application/zip") && sent.contains("test-content"));
            bot.handle(message(42, "private", "https://fixture.test/big"));
            String big = requests.poll(5, TimeUnit.SECONDS) + requests.poll(5, TimeUnit.SECONDS);
            assertTrue(big.contains("https://ruccola.site/d/") && big.contains("inline_keyboard"));
            assertFalse(big.contains("sendDocument"));
        }
    }

    @Test
    void expiryInvalidatesLinkBeforeDiskCleanup() throws Exception {
        try (var shortJobs = new Jobs(new ExtractorRegistry(List.of(new Extractor() {
            public boolean supports(URI url) { return true; }
            public Format defaultFormat() { return Format.ZIP; }
            public Path extract(URI url, Path dir, Format format) throws IOException {
                return Files.writeString(dir.resolve("result"), "test");
            }
        })), new Mp3Encoder("unused"), storage, 1, Duration.ofMillis(500))) {
            var job = shortJobs.submit(URI.create("https://fixture.test/post"), null);
            for (int i = 0; i < 100 && shortJobs.status(job.id()).state() != Jobs.State.READY; i++) Thread.sleep(10);
            var link = shortJobs.link(job.id());
            assertEquals(job.id(), shortJobs.resolveLink(link.token()));
            Thread.sleep(550);
            assertThrows(java.util.NoSuchElementException.class, () -> shortJobs.resolveLink(link.token()));
            shortJobs.cleanup();
            assertThrows(java.util.NoSuchElementException.class, () -> shortJobs.resolveLink(link.token()));
        }
    }

    @Test
    void pollsWithOffsetAndUsesNativeMediaMethods() throws Exception {
        try (var api = api()) {
            api.updates(123);
            String poll = requests.remove();
            assertTrue(poll.contains("getUpdates") && poll.contains("\"offset\":123"));
            var file = Files.writeString(storage.create(java.util.UUID.randomUUID()).resolve("test"), "media");
            api.upload(42, file, Format.MP3);
            assertTrue(requests.remove().contains("sendAudio"));
            api.upload(42, file, Format.MP4);
            assertTrue(requests.remove().contains("sendVideo"));
        }
    }
}
