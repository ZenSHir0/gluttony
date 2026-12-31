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
    private static byte[] tone;
    private volatile boolean audioTest;
    private volatile boolean failAudio;
    private volatile boolean rejectCdn;
    private final java.util.concurrent.atomic.AtomicInteger cdnReads = new java.util.concurrent.atomic.AtomicInteger();
    private int audioId = 100;
    private int promptId = 87;

    @BeforeAll
    static void makeVideo(@org.junit.jupiter.api.io.TempDir Path dir) throws Exception {
        Path file = dir.resolve("sample.mp4");
        assertEquals(0, new ProcessBuilder(System.getProperty("gluttony.ffmpeg"), "-nostdin", "-v", "error",
                "-f", "lavfi", "-i", "color=s=128x256:r=60:d=0.3", "-c:v", "mpeg4", file.toString())
                .inheritIO().start().waitFor());
        clip = Files.readAllBytes(file);
        Path wav = dir.resolve("tone.wav");
        assertEquals(0, new ProcessBuilder(System.getProperty("gluttony.ffmpeg"), "-nostdin", "-v", "error",
                "-f", "lavfi", "-i", "sine=frequency=440:duration=0.1", wav.toString()).inheritIO().start().waitFor());
        tone = Files.readAllBytes(wav);
    }

    private final java.util.concurrent.atomic.AtomicInteger extracted = new java.util.concurrent.atomic.AtomicInteger();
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
                byte[] response = (path.endsWith("/sendPhoto")
                        ? "{\"ok\":true,\"result\":{\"photo\":[{\"file_id\":\"reusable-id\"}]}}"
                        : "{\"ok\":true,\"result\":[]}").getBytes();
                if (path.endsWith("/sendAnimation"))
                    response = "{\"ok\":true,\"result\":{\"animation\":{\"file_id\":\"cached-gif\"}}}".getBytes();
                if (audioTest && path.endsWith("/sendMessage"))
                    response = ("{\"ok\":true,\"result\":{\"message_id\":" + (++promptId) + "}}").getBytes();
                if (path.endsWith("/sendAudio"))
                    response = ("{\"ok\":true,\"result\":{\"message_id\":" + (++audioId)
                            + ",\"audio\":{\"file_id\":\"cached-audio\"}}}").getBytes();
                boolean reject = rejectCdn && body.startsWith("{") && body.contains("https://video.twimg.com/");
                exchange.sendResponseHeaders(reject || failAudio && path.endsWith("/sendAudio") ? 400 : 200, response.length);
                exchange.getResponseBody().write(response);
            }
        });
        server.start();
        storage = new TempStorage();
        Extractor fixture = new Extractor() {
            public boolean supports(URI url) { return url.getHost().equals("fixture.test") || url.getHost().equals("youtu.be"); }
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
            case "/status/7" -> """
                    {"tweet":{"id":"7","author":{"screen_name":"alice"},"text":"Последний",
                     "replying_to_status":"6","quote":{"id":"99"}}}
                    """.getBytes();
            case "/status/6" -> """
                    {"tweet":{"id":"6","author":{"name":"B & C","screen_name":"bob"},"text":"Второй <3",
                     "replying_to_status":"5"}}
                    """.getBytes();
            case "/status/5" -> """
                    {"tweet":{"id":"5","author":{"screen_name":"alice"},"text":"Начало","replying_to_status":null,
                     "media":{"all":[{"type":"gif","url":"https://video.twimg.com/tweet_video/demo.mp4"}]}}}
                    """.getBytes();
            case "/status/8" -> """
                    {"tweet":{"id":"8","text":"Сохрани меня","replying_to_status":"8"}}
                    """.getBytes();
            case "/status/9" -> """
                    {"tweet":{"id":"9","text":"Сохрани меня","replying_to_status":"9999"}}
                    """.getBytes();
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
            case "/tweet_video/demo.mp4" -> { cdnReads.incrementAndGet(); yield clip; }
            default -> throw new IOException("Unexpected path");
        }));
        var twitter = new TwitterExtractor((dir, args, phase) -> fail(), "unused", (url, file) -> fail(), archive);
        var instagram = new com.gluttony.instagram.InstagramExtractor((dir, args, phase) -> fail(), "unused", uri -> {
            if (uri.getHost().equals("www.instagram.com")) {
                extracted.incrementAndGet();
                return new java.io.ByteArrayInputStream("""
                        <script>{"shortcode":"BXIpIiDBxIc","display_url":"https://pic.fbcdn.net/nasa.jpg"}</script>
                        """.getBytes());
            }
            cdnReads.incrementAndGet();
            return new java.io.ByteArrayInputStream(new byte[]{-1,-40,-1,0,0,0,0,0,0,0,0,0});
        }, Format.ZIP);
        var audio = new Extractor() {
            public boolean supports(URI url) { return "audio.test".equals(url.getHost()) || "soundcloud.com".equals(url.getHost())
                    || "music.youtube.com".equals(url.getHost()) && "/watch".equals(url.getPath()); }
            public Format defaultFormat() { return Format.MP3; }
            public Path extract(URI url, Path dir, Format format) throws IOException {
                if ("music.youtube.com".equals(url.getHost())) {
                    if ("v=blocked0000".equals(url.getQuery())) throw new com.gluttony.core.ExtractionException(
                            com.gluttony.core.ExtractionException.Reason.TRACK_NOT_ALLOWED);
                    Files.writeString(dir.resolve("title.txt"), url.getQuery());
                    return Files.write(dir.resolve("sample.wav"), tone);
                }
                Files.writeString(dir.resolve("title.txt"), "Old");
                Files.writeString(dir.resolve("artist.txt"), "Artist");
                return Files.write(dir.resolve("sample.wav"), tone);
            }
        };
        var pinterest = new com.gluttony.pinterest.PinterestExtractor(uri -> {
            if (!"www.pinterest.com".equals(uri.getHost())) {
                cdnReads.incrementAndGet();
                return new java.io.ByteArrayInputStream(clip);
            }
            return new java.io.ByteArrayInputStream("""
                    <script>{"entityId":"123456789","description":"CC0","videoUrl":"https://v1.pinimg.com/demo.mp4"}</script>
                    """.getBytes());
        }, uri -> fail());
        jobs = new Jobs(new ExtractorRegistry(List.of(fixture, twitter, instagram, audio, pinterest)), new Mp3Encoder(System.getProperty("gluttony.ffmpeg")),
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

    private void burst(TelegramBot bot, java.util.function.IntFunction<JsonNode> messages) throws Exception {
        try (var pool = Executors.newVirtualThreadPerTaskExecutor()) {
            var start = new CountDownLatch(1);
            var results = new java.util.ArrayList<Future<Void>>();
            for (int i = 0; i < 500; i++) {
                var update = messages.apply(i);
                results.add(pool.submit(() -> {
                    start.await();
                    bot.handle(update);
                    return null;
                }));
            }
            start.countDown();
            for (var result : results) result.get(10, TimeUnit.SECONDS);
        }
    }

    @Test
    void publicBurstSharesOneUploadAcross500DistinctChats() throws Exception {
        try (var bot = new TelegramBot(jobs, 42, api(), new PublicDownloads(jobs, ""), true)) {
            burst(bot, i -> message(1000 + i, "private", i % 2 == 0
                    ? "https://www.instagram.com/p/BXIpIiDBxIc/?igsh=" + i
                    : "https://instagram.com/nasa/p/BXIpIiDBxIc?img_index=1&igsh=" + i));
            var chats = new java.util.HashSet<Long>();
            int uploads = 0;
            var notices = new java.util.HashSet<Long>();
            for (int i = 0; i < 1000; i++) {
                String request = requests.poll(10, TimeUnit.SECONDS);
                assertNotNull(request, "missing response " + i);
                if (request.startsWith("/botTEST/sendMessage ")) {
                    assertTrue(request.contains(com.gluttony.core.Messages.text("accepted")));
                    notices.add(json.readTree(request.substring(request.indexOf('{'))).path("chat_id").asLong());
                    continue;
                }
                assertTrue(request.startsWith("/botTEST/sendPhoto "));
                var fields = json.readTree(request.substring(request.indexOf('{')));
                if ("https://pic.fbcdn.net/nasa.jpg".equals(fields.path("photo").asString())) uploads++;
                else assertEquals("reusable-id", fields.path("photo").asString());
                chats.add(fields.path("chat_id").asLong());
            }
            assertEquals(1, uploads);
            assertEquals(1, extracted.get());
            assertEquals(0, cdnReads.get());
            assertEquals(500, chats.size());
            assertEquals(chats, notices);
            for (long id = 1000; id < 1500; id++) assertTrue(chats.contains(id));
        }
    }

    @Test
    void sharedQueueLimitsAreIndependent() throws Exception {
        var queue = new SharedRequests();
        var first = queue.join(jobs, URI.create("https://fixture.test/one"), null, 1);
        assertSame(first, queue.join(jobs, URI.create("https://fixture.test/one"), null, 2));
        assertThrows(SharedRequests.Duplicate.class,
                () -> queue.join(jobs, URI.create("https://fixture.test/one"), null, 1));
        queue.join(jobs, URI.create("https://fixture.test/two"), null, 1);
        assertThrows(SharedRequests.ChatFull.class,
                () -> queue.join(jobs, URI.create("https://fixture.test/three"), null, 1));
        for (int i = 0; i < 14; i++)
            queue.join(jobs, URI.create("https://fixture.test/item" + i), null, 100 + i);
        int refused = 0;
        for (int i = 16; i < 500; i++) {
            try {
                queue.join(jobs, URI.create("https://fixture.test/item" + i), null, 100 + i);
            } catch (RejectedExecutionException full) {
                refused++;
            }
        }
        assertEquals(484, refused);
        assertSame(first, queue.join(jobs, URI.create("https://fixture.test/one"), null, 123));
        queue.leave(first, 1);
        queue.leave(first, 2);
        queue.leave(first, 123);
        queue.join(jobs, URI.create("https://fixture.test/full"), null, 123);
    }

    @Test
    void strangersCannotConsumeOwnerBudget() throws Exception {
        try (var bot = new TelegramBot(jobs, 42, api(), new PublicDownloads(jobs, ""))) {
            burst(bot, i -> message(1000 + i, "private", "https://fixture.test/post"));
            assertTrue(requests.isEmpty());
            bot.handle(message(42, "private", "/id"));
            assertTrue(requests.remove().contains("Telegram ID 42"));
        }
    }

    @Test
    void setupIdFloodHasGlobalBudget() throws Exception {
        try (var bot = new TelegramBot(jobs, 0, api(), new PublicDownloads(jobs, ""))) {
            burst(bot, i -> message(1000 + i, "private", "/id"));
            assertEquals(3, requests.size());
        }
    }

    @Test
    void ownerFloodStopsAtFourActiveDownloads() throws Exception {
        var gate = new CountDownLatch(1);
        var started = new CountDownLatch(1);
        var slow = new Extractor() {
            public boolean supports(URI url) { return true; }
            public Format defaultFormat() { return Format.TXT; }
            public Path extract(URI url, Path dir, Format format) throws IOException, InterruptedException {
                started.countDown();
                gate.await();
                return Files.writeString(dir.resolve("result"), "done");
            }
        };
        try (var busy = new Jobs(new ExtractorRegistry(List.of(slow)), new Mp3Encoder("unused"),
                storage, 1, Duration.ofMinutes(5))) {
            try (var bot = new TelegramBot(busy, 42, api(), new PublicDownloads(busy, ""))) {
                burst(bot, i -> message(42, "private", "https://fixture.test/post"));
                assertTrue(started.await(2, TimeUnit.SECONDS));
                for (int i = 0; i < 100 && requests.size() < 7; i++) Thread.sleep(25);
                assertEquals(4, requests.stream().filter(r -> r.contains(com.gluttony.core.Messages.text("accepted"))).count());
                assertEquals(1, requests.stream().filter(r -> r.contains("Слишком много")).count());
                assertEquals(7, requests.size());
                requests.clear();
                int rejected = 0;
                for (int i = 0; i < 500; i++) {
                    try {
                        busy.submit(URI.create("https://fixture.test/post"), null);
                    } catch (RejectedExecutionException full) {
                        rejected++;
                    }
                }
                assertEquals(471, rejected); // 1 running, 3 already queued, 29 free queue slots
            } finally {
                gate.countDown();
            }
        }
    }

    @Test
    void budgetRefillsWithoutSleeping() {
        var time = new java.util.concurrent.atomic.AtomicLong();
        var budget = new MessageBudget(1, time::get);
        assertEquals(MessageBudget.Decision.ACCEPT, budget.take());
        assertEquals(MessageBudget.Decision.WARN, budget.take());
        assertEquals(MessageBudget.Decision.DROP, budget.take());
        time.set(TimeUnit.SECONDS.toNanos(2));
        assertEquals(MessageBudget.Decision.ACCEPT, budget.take());
        assertEquals(MessageBudget.Decision.DROP, budget.take());
        time.set(TimeUnit.SECONDS.toNanos(30));
        assertEquals(MessageBudget.Decision.ACCEPT, budget.take());
        assertEquals(MessageBudget.Decision.WARN, budget.take());
    }

    @Test
    void gatewayForwardsOrdinaryUpdatesWithoutSecondPoller() throws Exception {
        var path = Files.createTempFile("gw-", ".sock");
        Files.delete(path);
        try (var listener = java.nio.channels.ServerSocketChannel.open(java.net.StandardProtocolFamily.UNIX);
             var bot = new TelegramBot(jobs, 42, api(), new PublicDownloads(jobs, ""))) {
            listener.bind(java.net.UnixDomainSocketAddress.of(path));
            listener.configureBlocking(false);
            org.springframework.test.util.ReflectionTestUtils.setField(bot, "gatewaySocket", path.toString());
            org.springframework.test.util.ReflectionTestUtils.setField(bot, "adminId", 42L);
            bot.start();
            assertTrue(next("setMyCommands").contains("all_private_chats"));
            assertTrue(next("setMyCommands").contains("\"chat_id\":42"));
            java.nio.channels.SocketChannel channel = null;
            for (int i = 0; i < 100 && channel == null; i++) {
                channel = listener.accept();
                if (channel == null) Thread.sleep(30);
            }
            assertNotNull(channel);
            try (var client = channel) {
                String line = "{\"message\":" + message(42, "private", "/id") + "}\n";
                var bytes = java.nio.ByteBuffer.wrap(line.getBytes(java.nio.charset.StandardCharsets.UTF_8));
                while (bytes.hasRemaining()) client.write(bytes);
                assertTrue(next("sendMessage").contains("42"));
                // Keep the gateway idle: delivery must run without a second incoming update.
                String link = "{\"message\":" + message(42, "private", "https://audio.test/one") + "}\n";
                bytes = java.nio.ByteBuffer.wrap(link.getBytes(java.nio.charset.StandardCharsets.UTF_8));
                while (bytes.hasRemaining()) client.write(bytes);
                assertTrue(next("sendMessage").contains(com.gluttony.core.Messages.text("accepted")));
                assertTrue(next("sendAudio").contains("audio/mpeg"));
            }
        } finally {
            Files.deleteIfExists(path);
        }
    }

    @Test
    void searchesSoundCloudAndDownloadsOnlyForOriginalChat() throws Exception {
        com.gluttony.media.YtDlpRunner runner = (dir, args, reason) -> {
            assertTrue(args.contains("--flat-playlist") && args.contains("--skip-download"));
            assertEquals("scsearch20:тест --version", args.getLast());
            Files.writeString(dir.resolve("track.txt"), """
                    {"id":"1","webpage_url":"https://soundcloud.com/one/test","title":"One","uploader":"Alice","license":"cc-zero"}
                    {"id":"2","webpage_url":"https://soundcloud.com/two/test","title":"Two","license":"NA"}
                    {"id":"3","webpage_url":"https://other.example/one/test","title":"Three","license":"cc0"}
                    """);
        };
        try (var bot = new TelegramBot(jobs, 0, api(), new PublicDownloads(jobs, ""), true, runner)) {
            bot.handle(message(42, "private", "/scsearch"));
            assertTrue(next("sendMessage").contains("/scsearch"));
            bot.handle(message(42, "private", "/scsearch тест --version"));
            next("sendMessage");
            String sent = next("sendMessage");
            var rows = json.readTree(sent.substring(sent.indexOf('{'))).path("reply_markup").path("inline_keyboard");
            assertEquals(2, rows.size());
            assertTrue(rows.get(0).get(0).path("text").asString().contains("Alice — One"));
            assertEquals("https://soundcloud.com/two/test", rows.get(1).get(0).path("url").asString());
            var key = rows.get(0).get(0).path("callback_data").asString();
            bot.callback(((tools.jackson.databind.node.ObjectNode) renameClick(43, 88)).put("data", key));
            assertTrue(next("answerCallbackQuery").contains("/scsearch"));
            bot.callback(((tools.jackson.databind.node.ObjectNode) renameClick(42, 88)).put("data", key));
            next("answerCallbackQuery");
            next("sendMessage");
            assertTrue(next("sendAudio").contains("rename"));
        }
    }

    @Test
    void inlineEmptyOffersPrivateHelpWithoutSendingLinks() throws Exception {
        try (var client = api()) {
            client.inlineResults("empty", List.of());
            String sent = next("answerInlineQuery");
            var answer = json.readTree(sent.substring(sent.indexOf('{')));
            assertEquals(0, answer.path("results").size());
            assertEquals("scsearch", answer.path("button").path("start_parameter").asString());
        }
    }

    @Test
    void inlineReturnsOnlyNativeAudioAndDebounces() throws Exception {
        var calls = new java.util.concurrent.atomic.AtomicInteger();
        com.gluttony.media.YtDlpRunner runner = (dir, args, reason) -> {
            calls.incrementAndGet();
            assertEquals("scsearch50:piano", args.getLast());
            Files.writeString(dir.resolve("track.txt"), """
                    {"id":"1","webpage_url":"https://soundcloud.com/one/test","title":"One","uploader":"Alice","license":"cc-zero","thumbnails":[{"id":"large","url":"https://i1.sndcdn.com/artworks-large.jpg"}]}
                    {"id":"2","webpage_url":"https://soundcloud.com/two/test","title":"Two","license":"NA"}
                    """);
        };
        try (var bot = new TelegramBot(jobs, 0, api(), new PublicDownloads(jobs, "https://ruccola.site"), true, runner)) {
            for (String q : List.of("pi","pian","piano")) bot.dispatch(json.readTree("""
                    {"inline_query":{"id":"%s","from":{"id":42},"query":"%s","offset":""}}
                    """.formatted(q,q)));
            String sent = next("answerInlineQuery");
            var rows = json.readTree(sent.substring(sent.indexOf('{'))).path("results");
            assertEquals(1, calls.get());
            assertEquals(1, rows.size());
            assertEquals("audio", rows.get(0).path("type").asString());
            assertEquals("Alice", rows.get(0).path("performer").asString());
            assertFalse(rows.get(0).has("input_message_content"));
            assertTrue(rows.get(0).path("audio_url").asString().matches("https://ruccola[.]site/d/[A-Za-z0-9_-]{43}/audio[.]mp3"));
            assertNull(requests.poll(200, TimeUnit.MILLISECONDS));
            bot.handle(message(42, "private", "https://soundcloud.com/one/test"));
            next("sendMessage");
            next("sendAudio");
            // The mock server records sendAudio before the client receives its file_id.
            long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(3);
            String cached;
            do {
                bot.dispatch(json.readTree("""
                        {"inline_query":{"id":"%d","from":{"id":42},"query":"  PIANO "}}
                        """.formatted(System.nanoTime())));
                cached = next("answerInlineQuery");
            } while (!cached.contains("audio_file_id") && System.nanoTime() < deadline);
            assertTrue(cached.contains("\"cache_time\":12") && cached.contains("\"is_personal\":true"));
            assertTrue(cached.contains("audio_file_id") && cached.contains("cached-audio"));
            assertEquals(1, calls.get());
        }
    }

    @Test
    void inlineUsesPersistedFilesAcrossChatsWithoutNetwork(@org.junit.jupiter.api.io.TempDir Path dir) throws Exception {
        try (var index = TrackIndex.open(dir.toString(), "test")) {
            index.save(java.util.stream.IntStream.rangeClosed(1, 20).mapToObj(i ->
                    new SoundCloudSearch.Track(URI.create("https://soundcloud.com/demo/" + i),
                            "Piano " + i, "Alice", true, Integer.toString(i), "cc-zero")).toList());
            index.remember("1", "ready-from-previous-run");
        }
        try (var bot = new TelegramBot(jobs, 0, api(), new PublicDownloads(jobs, "https://ruccola.site"), true,
                (folder, args, reason) -> fail("Should not start a search"), null, dir.toString(), 0)) {
            for (long user : List.of(42L, 43L)) {
                bot.dispatch(json.readTree("""
                    {"inline_query":{"id":"query%d","from":{"id":%d},"query":"pian ali"}}
                    """.formatted(user, user)));
                String reply = next("answerInlineQuery");
                assertTrue(reply.contains("ready-from-previous-run"));
                assertEquals(20, json.readTree(reply.substring(reply.indexOf('{'))).path("results").size());
            }
        }
    }

    @Test
    void inlineTypingInterruptsObsoleteSearch() throws Exception {
        var started = new CountDownLatch(1);
        var stopped = new CountDownLatch(1);
        com.gluttony.media.YtDlpRunner runner = (dir, args, reason) -> {
            if (args.getLast().equals("scsearch50:pi")) {
                started.countDown();
                try { Thread.sleep(8000); }
                catch (InterruptedException obsolete) { stopped.countDown(); throw obsolete; }
            }
            Files.writeString(dir.resolve("track.txt"), """
                    {"id":"1","webpage_url":"https://soundcloud.com/demo/song","title":"Piano","license":"cc-zero"}
                    """);
        };
        try (var bot = new TelegramBot(jobs, 0, api(), new PublicDownloads(jobs, "https://ruccola.site"), true, runner)) {
            String input = """
                    {"inline_query":{"id":"%1$s","from":{"id":42},"query":"%1$s"}}
                    """;
            bot.dispatch(json.readTree(input.formatted("pi")));
            assertTrue(started.await(2, TimeUnit.SECONDS));
            bot.dispatch(json.readTree(input.formatted("piano")));
            assertTrue(stopped.await(2, TimeUnit.SECONDS));
            assertTrue(next("answerInlineQuery").contains("\"inline_query_id\":\"piano\""));
        }
    }

    @Test
    void inlineQueueIsIndependentBoundedAndReclaimsCancelledSlots() throws Exception {
        var latch = new CountDownLatch(1);
        try {
            var running = new CountDownLatch(1);
            jobs.search(() -> { running.countDown(); latch.await(); return null; });
            assertTrue(running.await(2, TimeUnit.SECONDS));
            var obsolete = jobs.search(() -> 1);
            jobs.search(() -> 2);
            assertThrows(RejectedExecutionException.class, () -> jobs.search(() -> 3));
            assertEquals(42, jobs.lookup(() -> 42).get(2, TimeUnit.SECONDS));
            obsolete.cancel(true);
            var last = jobs.search(() -> 4);
            latch.countDown();
            assertEquals(4, last.get(2, TimeUnit.SECONDS));
        } finally {
            latch.countDown();
        }
    }

    @Test
    void inlineRanksTyposAndReorderedWordsWithoutDroppingAlternatives() {
        var uri = URI.create("https://soundcloud.com/demo/demo");
        var other = new SoundCloudSearch.Track(uri, "Acoustic Version", "Other", true);
        var near = new SoundCloudSearch.Track(uri, "Piano • Live", "Beyoncé", true);
        var exact = new SoundCloudSearch.Track(uri, "Pinao", "Beyonce", true);
        assertEquals(List.of(exact, near, other),
                TrackRanking.best("PINAO beyonce", List.of(other, near, exact), 20));
        assertEquals(List.of(near), TrackRanking.best("piano beyonce", List.of(other, near), 1));
    }

    @Test
    void inlineSendsFiveBeforeSlowSearchCompletes() throws Exception {
        var written = new CountDownLatch(1);
        var finish = new CountDownLatch(1);
        com.gluttony.media.YtDlpRunner runner = (dir, args, reason) -> {
            var file = dir.resolve("track.txt");
            String row = """
                    {"id":"%1$d","webpage_url":"https://soundcloud.com/demo/song%1$d","title":"Track %1$d","license":"cc-zero"}
                    """;
            for (int i = 1; i <= 5; i++)
                Files.writeString(file, row.formatted(i), StandardOpenOption.CREATE, StandardOpenOption.APPEND);
            written.countDown();
            finish.await(8, TimeUnit.SECONDS);
            var tail = new StringBuilder();
            for (int i = 5; i <= 30; i++) tail.append(row.formatted(i));
            Files.writeString(file, tail, StandardOpenOption.APPEND);
        };
        try (var bot = new TelegramBot(jobs, 0, api(), new PublicDownloads(jobs, "https://ruccola.site"), true, runner)) {
            bot.dispatch(json.readTree("""
                    {"inline_query":{"id":"fast","from":{"id":42},"query":"piano"}}
                    """));
            assertTrue(written.await(3, TimeUnit.SECONDS));
            String sent = requests.poll(2, TimeUnit.SECONDS);
            assertNotNull(sent, "Five matches should bypass the three-second wait");
            assertTrue(sent.startsWith("/botTEST/answerInlineQuery "));
            var first = json.readTree(sent.substring(sent.indexOf('{')));
            assertEquals(5, first.path("results").size());
            assertEquals(0, first.path("cache_time").asInt());
            assertEquals("5", first.path("next_offset").asString());
            finish.countDown();
            bot.dispatch(json.readTree("""
                    {"inline_query":{"id":"more","from":{"id":42},"query":"piano","offset":"5"}}
                    """));
            String more = next("answerInlineQuery");
            var second = json.readTree(more.substring(more.indexOf('{')));
            assertEquals("", second.path("next_offset").asString());
            assertEquals(15, second.path("results").size());
            for (int i = 0; i < 15; i++)
                assertEquals("Track " + (i + 6), second.path("results").get(i).path("title").asString());
        } finally {
            finish.countDown();
        }
    }

    @Test
    void slowInlineSearchReturnsCompleteLinesAndReusesRunningSearch() throws Exception {
        var finish = new CountDownLatch(1);
        var calls = new java.util.concurrent.atomic.AtomicInteger();
        com.gluttony.media.YtDlpRunner runner = (dir, args, reason) -> {
            calls.incrementAndGet();
            var file = dir.resolve("track.txt");
            Files.writeString(file, """
                    {"id":"1","webpage_url":"https://soundcloud.com/one/test","title":"First","license":"cc-zero"}
                    """ + "{\"id\":");
            finish.await(12, TimeUnit.SECONDS);
            Files.writeString(file, """
                    "2","webpage_url":"https://soundcloud.com/two/test","title":"Second","license":"public-domain"}
                    """, StandardOpenOption.APPEND);
        };
        try (var bot = new TelegramBot(jobs, 0, api(), new PublicDownloads(jobs, "https://ruccola.site"), true, runner)) {
            String input = """
                    {"inline_query":{"id":"%s","from":{"id":42},"query":"same"}}
                    """;
            bot.dispatch(json.readTree(input.formatted("a")));
            assertTrue(next("answerInlineQuery").contains("First"));
            bot.dispatch(json.readTree(input.formatted("b")));
            finish.countDown();
            assertTrue(next("answerInlineQuery").contains("Second"));
            assertEquals(1, calls.get());
        } finally {
            finish.countDown();
        }
    }

    @Test
    void registersPrivateCommandsAndSeparateAdminMenu() throws Exception {
        try (var client = api()) {
            client.registerCommands(true, 42, false);
            String common = next("setMyCommands");
            assertTrue(common.contains("all_private_chats") && common.contains("scsearch") && common.contains("unsubscribe"));
            assertFalse(common.contains("restart") || common.contains("broadcast"));
            String admin = next("setMyCommands");
            assertTrue(admin.contains("\"chat_id\":42") && admin.contains("restart") && admin.contains("scsearch"));
            client.registerCommands(false, 0, false);
            String direct = next("setMyCommands");
            assertTrue(direct.contains("mp3") && !direct.contains("subscribe"));
            client.registerCommands(false, 0, true);
            String setup = next("setMyCommands");
            assertTrue(setup.contains("\"id\"") && !setup.contains("mp3"));
        }
    }

    @Test
    void musicPlaylistSendsInOrderAndSkipsFailures() throws Exception {
        com.gluttony.media.YtDlpRunner runner = (dir, args, reason) -> {
            assertEquals("https://music.youtube.com/playlist?list=PLdemo", args.getLast());
            assertTrue(args.contains("--yes-playlist") && args.contains("--flat-playlist"));
            Files.writeString(dir.resolve("track.txt"), "aaaaaaaaaaa\nblocked0000\nNA\nbbbbbbbbbbb\n");
        };
        try (var bot = new TelegramBot(jobs, 0, api(), new PublicDownloads(jobs, ""), true, runner)) {
            bot.handle(message(42, "private", "/mp3 https://music.youtube.com/playlist?si=xyz&list=PLdemo"));
            assertTrue(next("sendMessage").contains("/cancel"));
            assertTrue(next("sendAudio").contains("aaaaaaaaaaa"));
            assertTrue(next("sendAudio").contains("bbbbbbbbbbb"));
            assertTrue(next("sendMessage").contains("Пропущено — 2"));
            bot.handle(message(42, "private", "/mp3 https://music.youtube.com/watch?v=ccccccccccc&list=PLdemo"));
            assertFalse(next("sendMessage").contains("/cancel"));
            assertTrue(next("sendAudio").contains("ccccccccccc"));
        }
    }

    @Test
    void musicPlaylistCancelDuringLookup() throws Exception {
        var resume = new CountDownLatch(1);
        com.gluttony.media.YtDlpRunner runner = (dir, args, reason) -> {
            resume.await(5, TimeUnit.SECONDS);
            Files.writeString(dir.resolve("track.txt"), "aaaaaaaaaaa\n");
        };
        try (var bot = new TelegramBot(jobs, 0, api(), new PublicDownloads(jobs, ""), true, runner)) {
            bot.handle(message(42, "private", "/mp3 https://music.youtube.com/playlist?list=PLdemo"));
            next("sendMessage");
            bot.handle(message(42, "private", "/cancel"));
            next("sendMessage");
            resume.countDown();
            assertTrue(next("sendMessage").contains("Остановил плейлист"));
        }
    }

    @Test
    void musicPlaylistPaginatesAndRejectsOtherHosts() throws Exception {
        assertNull(MusicPlaylists.playlistId(URI.create("https://music.youtube.com.evil.test/playlist?list=PLdemo")));
        assertNull(MusicPlaylists.playlistId(URI.create("https://music.youtube.com/playlist?list=one&list=two")));
        com.gluttony.media.YtDlpRunner runner = (dir, args, reason) -> {
            int first = Integer.parseInt(args.get(args.indexOf("--playlist-start") + 1));
            var data = new StringBuilder();
            for (int i = first; i <= 101; i++) data.append(String.format(java.util.Locale.ROOT, "%011d%n", i));
            Files.writeString(dir.resolve("track.txt"), data);
        };
        try (var client = api(); var pool = Executors.newVirtualThreadPerTaskExecutor()) {
            var playlist = new MusicPlaylists(jobs, client, runner);
            var ids = new java.util.concurrent.CopyOnWriteArrayList<String>();
            playlist.start(42, "PLdemo", pool, (chat, track) -> ids.add(track.getQuery()));
            next("sendMessage");
            assertTrue(next("sendMessage").contains("101"));
            assertEquals(101, new java.util.HashSet<>(ids).size());
        }
    }

    private String next(String method) throws Exception {
        String request = requests.poll(8, TimeUnit.SECONDS);
        assertNotNull(request, method);
        assertTrue(request.startsWith("/botTEST/" + method + " "), method);
        return request;
    }

    private JsonNode renameClick(long chat, int id) {
        return json.readTree("""
                {"id":"callback","data":"rename","from":{"id":%d},
                 "message":{"message_id":%d,"chat":{"type":"private","id":%d}}}
                """.formatted(chat, id, chat));
    }

    @Test
    void renamesOnlyTheChosenTrackAndDeletesAfterSuccess() throws Exception {
        audioTest = true;
        try (var bot = new TelegramBot(jobs, 0, api(), new PublicDownloads(jobs, ""), true)) {
            bot.handle(message(42, "private", "https://audio.test/one"));
            assertTrue(next("sendMessage").contains(com.gluttony.core.Messages.text("accepted")));
            assertTrue(next("sendAudio").contains("rename"));
            assertTrue(next("deleteMessage").contains("\"message_id\":88"));
            bot.handle(message(43, "private", "https://audio.test/one\u00a0"));
            next("sendMessage");
            var cached = next("sendAudio");
            assertTrue(cached.contains("cached-audio") && cached.contains("rename"));
            next("deleteMessage");
            bot.callback(renameClick(43, 101));
            assertTrue(next("answerCallbackQuery").contains(com.gluttony.core.Messages.text("rename.expired")));
            bot.callback(renameClick(43, 102));
            next("answerCallbackQuery");
            assertTrue(next("sendMessage").contains(com.gluttony.core.Messages.text("rename.artist").lines().findFirst().orElseThrow()));
            var artist = message(43, "private", "AC/DC");
            ((tools.jackson.databind.node.ObjectNode) artist).put("message_id", 98);
            bot.handle(artist);
            assertTrue(next("sendMessage").contains(com.gluttony.core.Messages.text("rename.title").lines().findFirst().orElseThrow()));
            var reply = message(43, "private", "Новое имя.mp3");
            ((tools.jackson.databind.node.ObjectNode) reply).put("message_id", 99);
            bot.handle(reply);
            var renamed = next("sendAudio");
            assertTrue(renamed.contains("filename=\"Новое имя.mp3\"") && renamed.contains("name=\"performer\"\r\n\r\nAC/DC\r\n") && renamed.contains("TPE1") && renamed.contains("TIT2")
                    && renamed.contains("name=\"title\"\r\n\r\nНовое имя\r\n"));
            for (int id : new int[]{90, 98, 91, 99})
                assertTrue(next("deleteMessage").contains("\"message_id\":" + id));
            String deletion = next("deleteMessage");
            assertTrue(deletion.contains("\"message_id\":102") && deletion.contains("\"chat_id\":43"));
            bot.callback(renameClick(42, 101));
            next("answerCallbackQuery");
            next("sendMessage");
            bot.handle(message(42, "private", "Другой автор"));
            next("sendMessage");
            failAudio = true;
            bot.handle(message(42, "private", "Failed"));
            next("sendAudio");
            assertTrue(next("sendMessage").contains(com.gluttony.core.Messages.text("rename.failed")));
            assertTrue(requests.isEmpty());
        }
    }

    @Test
    void menuEditsOneMessageAndChecksSender() throws Exception {
        try (var bot = new TelegramBot(jobs, 0, api(), new PublicDownloads(jobs, ""), true)) {
            var start = message(42, "private", "/start");
            ((tools.jackson.databind.node.ObjectNode) start.path("from")).put("first_name", "Аня <3");
            bot.handle(start);
            var welcome = requests.remove();
            var title = com.gluttony.core.Messages.text("menu.home.title");
            assertTrue(welcome.contains(title.replace("{name}", ", Аня &lt;3")) && welcome.contains("inline_keyboard"));
            for (String page : List.of("video","photo","audio","sites","help")) assertTrue(welcome.contains("menu:" + page));
            var query = json.readTree("""
                    {"id":"button","data":"menu:audio","from":{"id":42,"first_name":"Аня"},
                     "message":{"message_id":88,"chat":{"type":"private","id":42}}}
                    """);
            bot.callback(query);
            assertTrue(requests.remove().contains("answerCallbackQuery"));
            var edited = requests.remove();
            assertTrue(edited.contains("editMessageText") && edited.contains("\"message_id\":88"));
            assertTrue(edited.contains("/mp3") && edited.contains("menu:home"));
            ((tools.jackson.databind.node.ObjectNode) query).put("data","menu:home");
            bot.callback(query);
            requests.remove();
            assertTrue(requests.remove().contains(title.replace("{name}", ", Аня")));
            ((tools.jackson.databind.node.ObjectNode) query.path("from")).put("id",99);
            bot.callback(query);
            assertTrue(requests.isEmpty());
            assertFalse(com.gluttony.core.Messages.text("error.DOWNLOAD_FAILED").contains("DOWNLOAD_FAILED"));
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
    void captionAndHiddenLinkReuseAnimation() throws Exception {
        try (var bot = new TelegramBot(jobs, 0, api(), new PublicDownloads(jobs, ""), true)) {
            var msg = (tools.jackson.databind.node.ObjectNode) message(42, "private", "");
            msg.remove("text");
            msg.put("caption", "🎵 гифка и https://x.com/test/status/1");
            msg.putArray("caption_entities").addObject().put("type", "text_link").put("offset", 3)
                    .put("length", 5).put("url", "https://x.com/test/status/2");
            bot.handle(msg);
            next("sendMessage");
            assertTrue(next("sendAnimation").contains("https://video.twimg.com/tweet_video/demo.mp4"));
            bot.handle(message(43, "private", "вот: https://x.com/test/status/2!"));
            next("sendMessage");
            assertTrue(next("sendAnimation").contains("cached-gif"));
        }
    }

    @Test
    void mixedPostKeepsAnimationSeparate() throws Exception {
        var path = storage.create(java.util.UUID.randomUUID()).resolve("mixed.zip");
        try (var zip = new java.util.zip.ZipOutputStream(Files.newOutputStream(path))) {
            for (String name : List.of("01-photo.jpg","02-animation.mp4","03-video.mp4")) {
                zip.putNextEntry(new java.util.zip.ZipEntry(name));
                zip.write(name.endsWith("jpg") ? new byte[12] : clip);
                zip.closeEntry();
            }
        }
        api().album(42, path, "test-caption");
        assertTrue(next("sendPhoto").contains("test-caption"));
        assertFalse(next("sendAnimation").contains("test-caption"));
        assertTrue(next("sendVideo").contains("supports_streaming"));
    }

    @Test
    void threadFromLastReplyIncludesAncestorsAndReusesAnimation() throws Exception {
        try (var bot = new TelegramBot(jobs, 0, api(), new PublicDownloads(jobs, ""), true)) {
            for (long chat : List.of(42L, 43L)) {
                bot.handle(message(chat, "private", "https://x.com/alice/status/7"));
                next("sendMessage");
                var first = next("sendAnimation");
                assertTrue(first.contains("1/3") && first.contains("Начало") && first.contains("/alice/status/5"));
                assertTrue(first.contains(chat == 42 ? "ftyp" : "cached-gif"));
                var middle = next("sendMessage");
                assertTrue(middle.contains("2/3") && middle.contains("Второй &lt;3") && middle.contains("B &amp; C")
                        && middle.contains("/bob/status/6") && middle.contains("/i/status/5"));
                var last = next("sendMessage");
                assertTrue(last.contains("3/3") && last.contains("Последний") && last.contains("/alice/status/7")
                        && last.contains("/i/status/6") && !last.contains("/status/99"));
            }
        }
    }

    @Test
    void missingAndCyclicParentsKeepRequestedPost() throws Exception {
        try (var bot = new TelegramBot(jobs, 42, api(), new PublicDownloads(jobs, ""))) {
            for (String id : List.of("8", "9")) {
                bot.handle(message(42, "private", "https://x.com/test/status/" + id));
                next("sendMessage");
                assertTrue(next("sendMessage").contains(com.gluttony.core.Messages.text("twitter.partial")));
                assertTrue(next("sendMessage").contains("Сохрани меня"));
            }
        }
    }

    @Test
    void cdnDirectDoesNotDownloadAndDoesNotReplaceNormalDelivery() throws Exception {
        try (var bot = new TelegramBot(jobs, 0, api(), new PublicDownloads(jobs, ""), true)) {
            String pin = "https://www.pinterest.com/pin/123456789/";
            bot.handle(message(42, "private", "/direct " + pin));
            next("sendMessage");
            String links = next("sendMessage");
            assertTrue(links.contains("https://v1.pinimg.com/demo.mp4") && links.contains("is_disabled"));
            bot.handle(message(42, "private", pin));
            next("sendMessage");
            assertTrue(next("sendVideo").contains("https://v1.pinimg.com/demo.mp4"));
            bot.handle(message(42, "private", "/direct https://x.com/test/status/3"));
            next("sendMessage");
            assertTrue(next("sendMessage").contains("2. https://pbs.twimg.com/photo.jpg"));
            assertEquals(0, cdnReads.get());
        }
    }

    @Test
    void cdnDirectRejectsOtherServicesAndDoesNotDownloadInstagram() throws Exception {
        try (var bot = new TelegramBot(jobs, 0, api(), new PublicDownloads(jobs, ""), true)) {
            bot.handle(message(42, "private", "/direct https://youtu.be/big-valid"));
            assertTrue(next("sendMessage").contains("/direct"));
            bot.handle(message(42, "private", "/direct https://www.instagram.com/p/BXIpIiDBxIc/"));
            next("sendMessage");
            assertTrue(next("sendMessage").contains("https://pic.fbcdn.net/nasa.jpg"));
            bot.handle(message(42, "private", "/direct https://x.com/test/status/1"));
            next("sendMessage");
            assertTrue(next("sendMessage").contains(com.gluttony.core.Messages.text("direct.missing")));
            assertEquals(1, extracted.get());
            assertEquals(0, cdnReads.get());
        }
    }

    @Test
    void cdnRejectionFallsBackToPreparedLocalAnimation() throws Exception {
        rejectCdn = true;
        try (var bot = new TelegramBot(jobs, 0, api(), new PublicDownloads(jobs, ""), true)) {
            bot.handle(message(42, "private", "https://x.com/test/status/2"));
            next("sendMessage");
            assertTrue(next("sendAnimation").contains("https://video.twimg.com/"));
            String sent = next("sendAnimation");
            assertTrue(sent.contains("ftyp") && sent.contains("avc1") && sent.contains("Моя GIF"));
            assertTrue(sent.indexOf("moov") < sent.indexOf("mdat"));
            assertEquals(1, cdnReads.get());
        }
    }

    @Test
    void twitterPostUsesChatTextAndGifUsesAnimation() throws Exception {
        try (var bot = new TelegramBot(jobs, 42, api(), new PublicDownloads(jobs, ""))) {
            bot.handle(message(42, "private", "https://x.com/test/status/1"));
            String post = requests.poll(5, TimeUnit.SECONDS) + requests.poll(5, TimeUnit.SECONDS);
            assertTrue(post.contains("Привет из X &lt;b&gt;") && post.contains("<b>𝕏  ·  A &amp; B</b>"));
            assertTrue(post.contains("https://x.com/test/status/1") && post.contains("@test"));
            assertFalse(post.contains("sendDocument"));
            bot.handle(message(42, "private", "Смотри https://example.com/abc и (https://twitter.com/test/status/2), ещё https://x.com/test/status/1"));
            String gif = requests.poll(5, TimeUnit.SECONDS) + requests.poll(5, TimeUnit.SECONDS);
            assertTrue(gif.contains("sendAnimation") && gif.contains("https://video.twimg.com/") && gif.contains("Моя GIF"));
            assertTrue(!gif.contains("supports_streaming") && gif.contains("\"animation\""));
            assertFalse(gif.contains("sendDocument"));
            assertTrue(gif.contains("\"caption\"") && gif.contains("https://x.com/i/status/2"));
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
    void largeYouTubeVideoGetsLinkWithoutReencoding() throws Exception {
        try (var bot = new TelegramBot(jobs, 42, api(), new PublicDownloads(jobs, "https://ruccola.site"))) {
            bot.handle(message(42, "private", "https://youtu.be/big-valid"));
            next("sendMessage");
            var message = next("sendMessage");
            assertTrue(message.contains("https://ruccola.site/d/") && message.contains("web_app")
                    && message.contains("/watch") && message.contains("link_preview_options"));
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
            assertTrue(poll.contains("callback_query") && poll.contains("\"limit\":20") && poll.contains("getUpdates") && poll.contains("\"offset\":123"));
            var file = Files.writeString(storage.create(java.util.UUID.randomUUID()).resolve("test"), "media");
            Files.writeString(file.resolveSibling("artist.txt"), "Исполнитель");
            Files.writeString(file.resolveSibling("title.txt"), "Название");
            Files.writeString(file.resolveSibling("cover.jpg"), "artwork");
            api.upload(42, file, Format.MP3, null);
            String sent = requests.remove();
            assertTrue(sent.contains("name=\"thumbnail\""));
            assertTrue(sent.contains("sendAudio") && sent.contains("audio/mpeg"));
            assertTrue(sent.contains("name=\"performer\"\r\n\r\nИсполнитель\r\n"));
            assertTrue(sent.contains("name=\"title\"\r\n\r\nНазвание\r\n"));
            Files.write(file, clip);
            api.upload(42, file, Format.MP4, null);
            assertTrue(requests.remove().contains("sendVideo"));
        }
    }
}
