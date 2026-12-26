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
    private static byte[] clip;

    @BeforeAll
    static void makeVideo(@org.junit.jupiter.api.io.TempDir Path dir) throws Exception {
        Path file = dir.resolve("sample.mp4");
        assertEquals(0, new ProcessBuilder(System.getProperty("gluttony.ffmpeg"), "-nostdin", "-v", "error",
                "-f", "lavfi", "-i", "color=s=128x256:r=60:d=0.3", "-c:v", "mpeg4", file.toString())
                .inheritIO().start().waitFor());
        clip = Files.readAllBytes(file);
    }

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
            public Format defaultFormat(URI url) { return url.getPath().startsWith("/big") ? Format.MP4 : Format.ZIP; }
            public boolean accepts(Format format) { return format == Format.MP4 || format == Format.ZIP; }
            public Path extract(URI url, Path dir, Format format) throws IOException {
                Path file = dir.resolve("result." + format.extension());
                if (format == Format.ZIP) {
                    int count = switch (url.getPath()) {
                        case "/one" -> 1;
                        case "/many" -> 11;
                        default -> 2;
                    };
                    try (var zip = new java.util.zip.ZipOutputStream(Files.newOutputStream(file))) {
                        for (int i = 1; i <= count; i++) {
                            zip.putNextEntry(new java.util.zip.ZipEntry(i + (i == 2 ? "-video.mp4" : "-photo.jpg")));
                            zip.write(i == 2 ? clip : ("content-" + i + "!").getBytes());
                            zip.closeEntry();
                        }
                    }
                }
                if (url.getPath().startsWith("/big")) {
                    if (url.getPath().equals("/big-valid")) Files.write(file, clip);
                    try (var out = new java.io.RandomAccessFile(file.toFile(), "rw")) {
                        out.setLength(50_000_001);
                    }
                }
                return file;
            }
        };
        TwitterArchive archive = new TwitterArchive(uri -> new java.io.ByteArrayInputStream(switch (uri.getPath()) {
            case "/status/1" -> """
                    {"tweet":{"id":"1","author":{"name":"A & B","screen_name":"test"},"text":"Привет из X <b>"}}
                    """.getBytes();
            case "/status/2" -> """
                    {"tweet":{"id":"2","text":"Моя GIF","media":{"all":[
                     {"type":"video","url":"https://video.twimg.com/tweet_video/demo.mp4"}]}}}
                    """.getBytes();
            case "/status/4" -> """
                    {"tweet":{"id":"4","author":{"screen_name":"test"},"text":"%s","media":{"all":[
                    {"type":"photo","url":"https://pbs.twimg.com/photo.jpg"}]}}}
                    """.formatted("я".repeat(1100)).getBytes();
            case "/status/3" -> """
                    {"tweet":{"id":"3","author":{"name":"Alice","screen_name":"alice"},"media":{"all":[
                    {"type":"photo","url":"https://pbs.twimg.com/photo.jpg"},
                    {"type":"photo","url":"https://pbs.twimg.com/photo.jpg"}]}}}
                    """.getBytes();
            case "/photo.jpg" -> new byte[]{-1,-40,-1,0,0,0,0,0,0,0,0,0};
            case "/tweet_video/demo.mp4" -> clip;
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
        return new TelegramApi(URI.create("http://127.0.0.1:" + server.getAddress().getPort() + "/botTEST/"), System.getProperty("gluttony.ffmpeg"));
    }

    private JsonNode message(long id, String type, String text) {
        return json.createObjectNode().put("text", text)
                .set("chat", json.createObjectNode().put("id", id).put("type", type))
                .set("from", json.createObjectNode().put("id", id));
    }

    @Test
    void vkQrOnlyGoesToOwner() throws Exception {
        try (var bot = new TelegramBot(jobs, 42, api(), new PublicDownloads(jobs, ""),
                new VkLogin("123", "https://example.org"))) {
            bot.handle(message(43, "private", "/vk_login"));
            bot.handle(message(42, "group", "/vk_login"));
            assertTrue(requests.isEmpty());
            bot.handle(message(42, "private", "/vk_login"));
            var sent = requests.remove();
            assertTrue(sent.contains("sendPhoto") && sent.contains("image/png") && sent.contains("https://id.vk.com/authorize"));
            assertFalse(sent.contains("code_verifier"));
        }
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
            assertFalse(requests.remove().contains("/zip"));
        }
    }

    @Test
    void twitterPostUsesChatTextAndGifUsesVideo() throws Exception {
        try (var bot = new TelegramBot(jobs, 42, api(), new PublicDownloads(jobs, ""))) {
            bot.handle(message(42, "private", "https://x.com/test/status/1"));
            String post = requests.poll(5, TimeUnit.SECONDS) + requests.poll(5, TimeUnit.SECONDS);
            assertTrue(post.contains("Привет из X &lt;b&gt;") && post.contains("<b>𝕏  ·  A &amp; B</b>"));
            assertTrue(post.contains("https://x.com/test/status/1") && post.contains("@test"));
            assertFalse(post.contains("sendDocument"));
            bot.handle(message(42, "private", "https://twitter.com/test/status/2"));
            String gif = requests.poll(5, TimeUnit.SECONDS) + requests.poll(5, TimeUnit.SECONDS);
            assertTrue(gif.contains("sendVideo") && gif.contains("ftypisom") && gif.contains("Моя GIF"));
            assertTrue(gif.contains("supports_streaming") && gif.contains("avc1"));
            assertTrue(gif.indexOf("moov") < gif.indexOf("mdat"));
            assertFalse(gif.contains("sendDocument"));
            assertTrue(gif.contains("name=\"caption\"") && gif.contains("https://x.com/i/status/2"));
            bot.handle(message(42, "private", "https://x.com/alice/status/3"));
            String album = requests.poll(5, TimeUnit.SECONDS) + requests.poll(5, TimeUnit.SECONDS);
            assertTrue(album.contains("sendMediaGroup") && album.contains("Alice") && album.contains("@alice"));
            assertEquals(1, album.split("https://x.com/alice/status/3").length - 1);
        }
    }

    @Test
    void longPhotoPostSendsFullTextSeparately() throws Exception {
        try (var bot = new TelegramBot(jobs, 42, api(), new PublicDownloads(jobs, ""))) {
            bot.handle(message(42, "private", "https://x.com/test/status/4"));
            String sent = requests.poll(5, TimeUnit.SECONDS) + requests.poll(5, TimeUnit.SECONDS)
                    + requests.poll(5, TimeUnit.SECONDS);
            assertTrue(sent.contains("я".repeat(1100)) && sent.contains("https://x.com/test/status/4"));
            assertTrue(sent.contains("sendPhoto"));
            assertFalse(sent.contains("name=\"caption\""));
        }
    }

    @Test
    void longPostsKeepEmojiAndAuthorAcrossMessages() {
        var cards = TwitterCard.render(new Extractor.Post("4", "Alice", "alice", "x".repeat(3799) + "🌙<end>"));
        assertEquals(2, cards.size());
        assertTrue(cards.getLast().contains("🌙&lt;end&gt;"));
        assertTrue(cards.stream().allMatch(card -> card.contains("@alice") && card.contains("https://x.com/alice/status/4")));
    }

    @Test
    void deliversMixedAlbumAndLinksLargeVideo() throws Exception {
        try (var bot = new TelegramBot(jobs, 42, api(), new PublicDownloads(jobs, "https://ruccola.site"))) {
            bot.handle(message(42, "private", "https://fixture.test/post"));
            String sent = requests.poll(5, TimeUnit.SECONDS) + requests.poll(5, TimeUnit.SECONDS);
            assertTrue(sent.contains("\"supports_streaming\":true"));
            assertTrue(sent.contains("sendMediaGroup") && sent.contains("attach://item0") && sent.contains("attach://item1"));
            assertTrue(sent.contains("image/jpeg") && sent.contains("video/mp4"));
            assertTrue(sent.contains("content-1!") && sent.indexOf("content-1!") < sent.indexOf("ftyp"));
            assertFalse(sent.contains("sendDocument") || sent.contains("application/zip"));
            bot.handle(message(42, "private", "https://fixture.test/big-valid"));
            String compressed = requests.poll(10, TimeUnit.SECONDS) + requests.poll(10, TimeUnit.SECONDS);
            assertTrue(compressed.contains("sendVideo") && compressed.contains("supports_streaming"));
            bot.handle(message(42, "private", "https://fixture.test/big"));
            String big = requests.poll(5, TimeUnit.SECONDS) + requests.poll(5, TimeUnit.SECONDS);
            assertTrue(big.contains("https://ruccola.site/d/") && big.contains("inline_keyboard"));
            assertFalse(big.contains("sendDocument"));
        }
    }

    @Test
    void sendsSinglePhotoAndSplitsElevenItems() throws Exception {
        try (var bot = new TelegramBot(jobs, 42, api(), new PublicDownloads(jobs, ""))) {
            bot.handle(message(42, "private", "https://fixture.test/one"));
            String one = requests.poll(5, TimeUnit.SECONDS) + requests.poll(5, TimeUnit.SECONDS);
            assertTrue(one.contains("sendPhoto") && one.contains("image/jpeg"));
            bot.handle(message(42, "private", "https://fixture.test/many"));
            var batches = new java.util.ArrayList<String>();
            for (int i = 0; i < 3; i++) {
                String request = requests.poll(5, TimeUnit.SECONDS);
                assertNotNull(request);
                if (request.contains("sendMediaGroup")) batches.add(request);
            }
            assertEquals(2, batches.size());
            assertEquals(9, batches.getFirst().split("attach://").length - 1);
            assertEquals(2, batches.getLast().split("attach://").length - 1);
            assertTrue(batches.getLast().contains("content-11!"));
            for (String command : List.of("/zip", "/json")) {
                bot.handle(message(42, "private", command + " https://fixture.test/post"));
                assertTrue(requests.remove().contains("не поддерживается"));
            }
        }
    }

    @Test
    void convertsWebpAndCleansUpAfterFailedSend(@org.junit.jupiter.api.io.TempDir Path dir) throws Exception {
        String ffmpeg = System.getProperty("gluttony.ffmpeg");
        Path source = dir.resolve("photo.webp");
        assertEquals(0, new ProcessBuilder(ffmpeg, "-nostdin", "-v", "error", "-f", "lavfi", "-i",
                "color=s=64x64", "-frames:v", "1", source.toString()).inheritIO().start().waitFor());
        Path archive = dir.resolve("attachments.zip");
        try (var zip = new java.util.zip.ZipOutputStream(Files.newOutputStream(archive))) {
            zip.putNextEntry(new java.util.zip.ZipEntry("01-photo.webp"));
            Files.copy(source, zip);
        }
        var error = assertThrows(IOException.class, () -> TelegramAlbum.deliver(archive, ffmpeg, (files, first) -> {
            assertNotNull(javax.imageio.ImageIO.read(files.getFirst().toFile()));
            assertTrue(files.getFirst().toString().endsWith(".jpg"));
            throw new IOException("send failed");
        }));
        assertEquals("send failed", error.getMessage());
        try (var paths = Files.list(dir)) {
            assertEquals(2, paths.count());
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
            Files.writeString(file.resolveSibling("artist.txt"), "Исполнитель");
            Files.writeString(file.resolveSibling("title.txt"), "Название");
            api.upload(42, file, Format.MP3, null);
            String sent = requests.remove();
            assertTrue(sent.contains("sendAudio") && sent.contains("audio/mpeg"));
            assertTrue(sent.contains("name=\"performer\"\r\n\r\nИсполнитель\r\n"));
            assertTrue(sent.contains("name=\"title\"\r\n\r\nНазвание\r\n"));
            Files.write(file, clip);
            api.upload(42, file, Format.MP4, null);
            assertTrue(requests.remove().contains("sendVideo"));
        }
    }
}
