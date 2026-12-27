package com.gluttony;

import com.gluttony.media.YtDlpRunner;
import com.gluttony.twitter.TwitterExtractor;
import com.gluttony.twitter.TwitterArchive;
import com.gluttony.instagram.InstagramExtractor;
import com.gluttony.tiktok.TikTokPhotos;
import java.io.ByteArrayInputStream;
import java.util.zip.ZipInputStream;
import org.junit.jupiter.params.provider.CsvSource;
import com.gluttony.core.ExtractionException;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import com.gluttony.processing.Mp3Encoder;
import com.gluttony.core.Format;
import org.springframework.context.annotation.Primary;
import org.springframework.beans.factory.annotation.Autowired;
import java.nio.file.Files;
import static com.gluttony.core.ExtractionException.Reason.LOOKUP_FAILED;
import com.gluttony.soundcloud.SoundCloudExtractor;
import org.junit.jupiter.api.Test;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.context.annotation.Bean;
import tools.jackson.databind.ObjectMapper;

import java.io.IOException;
import java.net.URI;
import java.net.http.*;
import java.nio.file.Path;

import static org.junit.jupiter.api.Assertions.*;

@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT,
        properties = {"gluttony.publicorigin=https://ruccola.site", "gluttony.ytdlp=missing-yt-dlp-test"})
class JobApiTest {
    @TestConfiguration
    static class Fixture {
        @Bean
        @Primary
        TikTokPhotos localTikTokPhotos() {
            return new TikTokPhotos(uri -> switch (uri.toString()) {
                case "https://www.tiktok.com/@demo/video/456" -> new ByteArrayInputStream("""
                    <script id="__UNIVERSAL_DATA_FOR_REHYDRATION__" type="application/json">
                    {"__DEFAULT_SCOPE__":{"webapp.video-detail":{"itemInfo":{"itemStruct":{
                      "id":"456","music":{"playUrl":"https://unused.invalid/music"},
                      "imagePost":{"images":[
                        {"imageURL":{"urlList":["https://p16.tiktokcdn.com/first.jpg?sig=abc"]}},
                        {"imageURL":{"urlList":["https://p19.tiktokcdn-us.com/second.webp"]}}
                      ]}
                    }}}}}
                    </script>
                    """.getBytes());
                case "https://www.tiktok.com/@demo/video/123" -> new ByteArrayInputStream("""
                    <script id='SIGI_STATE'>{"ItemModule":{"123":{"id":"123","video":{}}}}</script>
                    """.getBytes());
                case "https://p16.tiktokcdn.com/first.jpg?sig=abc" ->
                        new ByteArrayInputStream(new byte[]{-1,-40,-1,0,0,0,0,0,0,0,0,1});
                case "https://p19.tiktokcdn-us.com/second.webp" -> new ByteArrayInputStream("RIFF1234WEBP".getBytes());
                default -> throw new IOException("Unexpected URI " + uri);
            }, uri -> URI.create("https://www.tiktok.com/@demo/" + switch (uri.getPath()) {
                case "/clip/" -> "video/123";
                case "/t/slides/" -> "video/456";
                default -> "photo/456?share=1";
            }));
        }

        @Bean
        @Primary
        InstagramExtractor.Transport instagramFixture() {
            return uri -> switch (uri.toString()) {
                case "https://www.instagram.com/p/Mixed/" -> new ByteArrayInputStream("""
                    <script type="application/json">
                    {"data":{"items":[{"code":"Mixed","media_type":8,"carousel_media_count":4,
                     "caption":{"text":"CC0"},"carousel_media":[
                       {"media_type":1,"image_versions2":{"candidates":[
                         {"width":1,"height":1,"url":"https://s.cdninstagram.com/thumb"},
                         {"width":50,"height":50,"url":"https://s.cdninstagram.com/photo"}]}},
                       {"media_type":2,"video_versions":[{"url":"https://s.cdninstagram.com/video"}]},
                       {"media_type":1,"display_url":"https://s.cdninstagram.com/b"},
                       {"media_type":2,"video_url":"https://s.cdninstagram.com/video2"}
                     ]}]}}
                    </script>
                    """.getBytes());
                case "https://www.instagram.com/reel/Example/" -> new ByteArrayInputStream("""
                    <script>{"shortcode":"Example","is_video":true,
                    "edge_media_to_caption":{"edges":[{"node":{"text":"Public Domain"}}]},
                    "video_url":"https://s.cdninstagram.com/video"}</script>
                    """.getBytes());
                case "https://s.cdninstagram.com/photo" -> new ByteArrayInputStream(new byte[]{-1,-40,-1,0,0,0,0,0,0,0,0,1});
                case "https://s.cdninstagram.com/b" -> new ByteArrayInputStream(new byte[]{-119,80,78,71,13,10,26,10,0,0,0,2});
                case "https://s.cdninstagram.com/video", "https://s.cdninstagram.com/video2" ->
                        new ByteArrayInputStream("0000ftypisom".getBytes());
                default -> throw new IOException("No public page");
            };
        }

        @Bean
        @Primary
        TwitterArchive.Transport attachments() {
            return uri -> switch (uri.toString()) {
                case "https://api.fxtwitter.com/status/123" -> new ByteArrayInputStream("""
                        {"tweet":{"id":"123","author":{"screen_name":"test"},"text":"Привет"}}
                        """.getBytes());
                case "https://api.fxtwitter.com/status/789" -> new ByteArrayInputStream("""
                        {"tweet":{"id":"789","text":"wow","media":{"videos":[
                          {"type":"gif","url":"https://video.twimg.com/B.mp4"}]}}}
                        """.getBytes());
                case "https://api.fxtwitter.com/status/456" -> new ByteArrayInputStream("""
                        {"tweet":{"id":"456","text":"CC0","media":{"all":[
                          {"type":"photo","url":"https://pbs.twimg.com/media/A.jpg"},
                          {"type":"video","url":"https://video.twimg.com/B.mp4"},
                          {"type":"photo","url":"https://pbs.twimg.com/media/C.png"},
                          {"type":"video","url":"https://video.twimg.com/D.mp4"}
                        ]}}}
                        """.getBytes());
                case "https://pbs.twimg.com/media/A.jpg" -> new ByteArrayInputStream(new byte[]{-1,-40,-1,0,0,0,0,0,0,0,0,1});
                case "https://pbs.twimg.com/media/C.png" -> new ByteArrayInputStream(new byte[]{-119,80,78,71,13,10,26,10,0,0,0,2});
                case "https://video.twimg.com/B.mp4", "https://video.twimg.com/D.mp4" ->
                        new ByteArrayInputStream("0000ftypisom".getBytes());
                default -> throw new IOException("Unexpected URI " + uri);
            };
        }

        @Bean
        @Primary
        TwitterExtractor.Posts localPost() {
            return (uri, file) -> {
                assertEquals("publish.x.com", uri.getHost());
                assertTrue(uri.getQuery().contains("https://twitter.com/test/status/123"));
                Files.writeString(file, "{\"html\":\"<p>hello</p>\",\"author_name\":\"test\"}");
            };
        }

        @Bean
        @Primary
        YtDlpRunner localTrack(Mp3Encoder encoder) {
            return (dir, args, phase) -> {
                if (phase == LOOKUP_FAILED) {
                    assertTrue(args.contains("--simulate"));
                    String license = switch (URI.create(args.getLast()).getPath()) {
                        case "/blocked" -> "all-rights-reserved";
                        case "/shorts/abcd_123-45", "/@demo/video/321" -> "Public Domain";
                        case "/public" -> "Public Domain";
                        default -> "cc0";
                    };
                    String media = switch (URI.create(args.getLast()).getHost()) {
                        case "youtu.be", "www.youtube.com" -> "Youtube:abcd_123-45:";
                        case "www.tiktok.com", "vm.tiktok.com" -> "TikTok:123:";
                        case "twitter.com" -> "Twitter:123:";
                        case "www.instagram.com" -> "Instagram:Fallback:";
                        default -> "Soundcloud:123:";
                    };
                    Files.writeString(dir.resolve("track.txt"), media + license);
                    Files.writeString(dir.resolve("title.txt"), "Sample Title");
                    Files.writeString(dir.resolve("artist.txt"), "Sample Artist");
                    return;
                }
                if (args.getLast().contains("soundcloud")) assertEquals("https://api.soundcloud.com/tracks/123", args.getLast());
                if (args.contains("matched.txt")) {
                    assertTrue(args.contains("--no-simulate"));
                    assertTrue(args.get(args.indexOf("--match-filter") + 1).contains("id=abcd_123-45 & license~="));
                    Files.writeString(dir.resolve("title.txt"), "Sample Title");
                    Files.writeString(dir.resolve("artist.txt"), "Sample Artist");
                }
                assertTrue(args.contains("--match-filter"));
                Path wav = dir.resolve(args.get(args.indexOf("--output") + 1));
                if (wav.toString().endsWith(".mp4")) {
                    assertTrue(args.get(args.indexOf("--format") + 1).contains("ext=mp4"));
                    if (args.getLast().contains("/shorts/") || args.getLast().endsWith("/321")) {
                        var selector = args.get(args.indexOf("--format") + 1);
                        assertTrue(selector.contains("+bestaudio") && !selector.contains("[acodec=none]"));
                        assertEquals(ExtractionException.Reason.DOWNLOAD_FAILED, phase);
                    }
                    int code = new ProcessBuilder(encoder.executable(), "-v", "error", "-f", "lavfi", "-i",
                            "color=s=32x32:d=0.3", "-f", "lavfi", "-i", "sine=frequency=440:duration=0.3",
                            "-c:a", "aac", "-c:v", "mpeg4", wav.toString()).inheritIO().start().waitFor();
                    if (code != 0) throw new IOException("Video fixture failed");
                    return;
                }
                int exit = new ProcessBuilder(encoder.executable(), "-v", "error", "-f", "lavfi", "-i",
                        "anullsrc", "-t", "0.2", "-f", "wav", wav.toString()).inheritIO().start().waitFor();
                if (exit != 0) throw new IOException("Fixture failed");
            };
        }
    }

    @LocalServerPort int port;

    @Test
    void healthWorksWithoutTelegramCredentials() throws Exception {
        try (var client = HttpClient.newHttpClient()) {
            var request = HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + port + "/health")).build();
            var response = client.send(request, HttpResponse.BodyHandlers.ofString());
            assertEquals(200, response.statusCode());
            assertEquals("UP", new ObjectMapper().readTree(response.body()).get("status").asString());
            assertEquals("FAILED", new ObjectMapper().readTree(response.body()).get("ytDlpStartup").asString());
        }
    }
    @Autowired SoundCloudExtractor extractor;
    @Autowired PublicDownloads downloads;

    @Test
    void recognizesSingleTrackLinks() {
        assertTrue(extractor.supports(URI.create("https://on.soundcloud.com/ovBMLZdiYCHEeofzrU")));
        assertTrue(extractor.supports(URI.create("https://soundcloud.com/artist/title?si=123")));
        assertFalse(extractor.supports(URI.create("https://soundcloud.com/artist/sets/album")));
        assertFalse(extractor.supports(URI.create("https://on.soundcloud.com.example.org/test")));
    }

    @ParameterizedTest
    @ValueSource(strings = {"Soundcloud:123:NA", "Soundcloud:123:", "Soundcloud:123:cc-by",
            "Soundcloud:123:cc0\nSoundcloud:456:cc0", "Generic:123:cc0"})
    void rejectsBeforeDownload(String metadata, @TempDir Path temp) {
        var guarded = new SoundCloudExtractor((dir, args, phase) -> {
            assertEquals(LOOKUP_FAILED, phase);
            Files.writeString(dir.resolve("track.txt"), metadata);
        }, "unused");
        assertThrows(ExtractionException.class,
                () -> guarded.extract(URI.create("https://on.soundcloud.com/test"), temp, Format.MP3));
    }

    @ParameterizedTest
    @CsvSource({
            "www.tiktok.com/@demo/photo/456?lang=en,,ZIP", "m.tiktok.com/@demo/photo/456/,zip,ZIP",
            "vm.tiktok.com/pics/,,ZIP", "vt.tiktok.com/pics/,zip,ZIP", "www.tiktok.com/t/slides/,,ZIP",
            "vt.tiktok.com/clip/,,MP4", "tiktok.com/@demo/photo/456,mp4,INVALID",
            "www.instagram.com/p/Mixed/?img_index=2,,ZIP", "instagram.com/demo/p/Mixed,zip,ZIP",
            "instagram.com/reel/Example/,,MP4", "m.instagram.com/reels/Fallback/,mp4,MP4",
            "instagram.com/p/Mixed/,mp4,INVALID", "instagram.com/reel/Example/,zip,INVALID",
            "instagram.com.example.org/p/Mixed/,zip,INVALID", "instagram.com/stories/test/123,,INVALID",
            "x.com/test/status/456/photo/2,zip,ZIP", "twitter.com/i/web/status/456,ZIP,ZIP",
            "youtu.be/abcd_123-45,zip,INVALID",
            "on.soundcloud.com/example,,MP3", "on.soundcloud.com/public,,MP3", "on.soundcloud.com/blocked,,MP3",
            "youtu.be/abcd_123-45,mp3,MP3", "www.youtube.com/watch?v=abcd_123-45,mp4,MP4",
            "www.youtube.com/shorts/abcd_123-45,,MP4", "www.tiktok.com/@demo/video/123,,MP4",
            "vm.tiktok.com/xyz/,MP4,MP4", "www.tiktok.com/@demo/video/321,,MP4",
            "x.com/test/status/123,json,JSON", "twitter.com/test/status/456,mp4,MP4",
            "x.com/test/status/123,,TXT", "twitter.com/test/status/789,,MP4", "x.com/test/status/789,mp4,MP4",
            "vm.tiktok.com/test,mp3,INVALID", "youtu.be/abcd_123-45,json,INVALID",
            "youtube.com.example.org/watch?v=abcd_123-45,mp4,INVALID", "x.com/test/status/123,mp3,INVALID"
    })
    void processesLink(String link, String requested, String expected) throws Exception {
        boolean blocked = link.endsWith("/blocked");
        String format = requested == null ? "" : ",\"format\":\"" + requested + "\"";
        String base = "http://127.0.0.1:" + port + "/api/v1/jobs";
        try (var client = HttpClient.newHttpClient()) {
            var post = HttpRequest.newBuilder(URI.create(base)).header("Content-Type", "application/json")
                    .POST(HttpRequest.BodyPublishers.ofString("{\"url\":\"https://" + link + "\"" + format + "}")).build();
            var created = client.send(post, HttpResponse.BodyHandlers.ofString());
            if (expected.equals("INVALID")) {
                assertEquals(400, created.statusCode());
                return;
            }
            assertEquals(202, created.statusCode(), created.body());
            var mapper = new ObjectMapper();
            if (requested == null && (link.startsWith("vm.") || link.startsWith("vt.") || link.contains("/t/")
                    || link.contains("/status/"))) {
                assertTrue(mapper.readTree(created.body()).get("format").isNull());
            } else {
                assertEquals(expected, mapper.readTree(created.body()).get("format").asString());
            }
            String job = base + "/" + mapper.readTree(created.body()).get("id").asString();
            String state = "";
            for (int i = 0; i < 100; i++) {
                var response = client.send(HttpRequest.newBuilder(URI.create(job)).build(), HttpResponse.BodyHandlers.ofString());
                var status = mapper.readTree(response.body());
                state = status.get("state").asString();
                if (state.equals("READY")) assertEquals(expected, status.get("format").asString());
                if ("FAILED".equals(state)) assertEquals("TRACK_NOT_ALLOWED", status.get("error").asString());
                if (state.equals("READY") || state.equals("FAILED")) break;
                Thread.sleep(100);
            }
            assertEquals(blocked ? "FAILED" : "READY", state);
            var file = client.send(HttpRequest.newBuilder(URI.create(job + "/download")).build(),
                    HttpResponse.BodyHandlers.ofByteArray());
            if (blocked) {
                assertEquals(409, file.statusCode());
                return;
            }
            assertEquals(200, file.statusCode());
            if (link.equals("on.soundcloud.com/example") || expected.equals("MP4")) {
                var issue = HttpRequest.newBuilder(URI.create(job + "/link"))
                        .POST(HttpRequest.BodyPublishers.noBody()).build();
                var issued = client.send(issue, HttpResponse.BodyHandlers.ofString());
                assertEquals(200, issued.statusCode());
                var info = mapper.readTree(issued.body());
                var publicUrl = URI.create(info.get("url").asString());
                assertEquals("ruccola.site", publicUrl.getHost());
                assertTrue(publicUrl.getPath().matches("/d/[a-zA-Z0-9_-]{43}"));
                assertEquals(info, mapper.readTree(client.send(issue, HttpResponse.BodyHandlers.ofString()).body()));
                String origin = "http://127.0.0.1:" + port;
                var local = URI.create(origin + publicUrl.getPath());
                var bytes = HttpResponse.BodyHandlers.ofByteArray();
                var starts = new java.util.concurrent.atomic.AtomicInteger();
                String audioUrl = downloads.offerAudio(() -> {
                    starts.incrementAndGet();
                    return java.util.UUID.fromString(job.substring(job.lastIndexOf('/') + 1));
                });
                var audio = URI.create(origin + URI.create(audioUrl).getPath());
                assertEquals(0, starts.get());
                var probeAudio = client.send(HttpRequest.newBuilder(audio).HEAD().build(), bytes);
                var track = client.send(HttpRequest.newBuilder(audio).build(), bytes);
                assertEquals(1, starts.get());
                if (expected.equals("MP3")) {
                    assertEquals(200, probeAudio.statusCode());
                    assertEquals(200, track.statusCode());
                    assertEquals("audio/mpeg", track.headers().firstValue("Content-Type").orElseThrow());
                    assertArrayEquals(file.body(), track.body());
                } else {
                    assertEquals(404, track.statusCode());
                }
                var player = client.send(HttpRequest.newBuilder(URI.create(local + "/watch")).build(),
                        HttpResponse.BodyHandlers.ofString());
                var stream = client.send(HttpRequest.newBuilder(URI.create(local + "/video.mp4"))
                        .header("Range", "bytes=0-1").build(), bytes);
                if (expected.equals("MP4")) {
                    assertEquals(200, player.statusCode());
                    assertTrue(player.body().contains("<video controls") && player.body().contains(publicUrl + "/video.mp4"));
                    assertEquals(206, stream.statusCode());
                    assertTrue(stream.headers().firstValue("Content-Disposition").orElseThrow().startsWith("inline"));
                    assertArrayEquals(java.util.Arrays.copyOf(file.body(), 2), stream.body());
                } else {
                    assertEquals(404, player.statusCode());
                    assertEquals(404, stream.statusCode());
                }
                var whole = client.send(HttpRequest.newBuilder(local).build(), bytes);
                assertEquals(200, whole.statusCode());
                assertArrayEquals(file.body(), whole.body());
                assertTrue(whole.headers().firstValue("Cache-Control").orElseThrow().contains("no-store"));
                var part = client.send(HttpRequest.newBuilder(local).header("Range", "bytes=2-10").build(), bytes);
                assertEquals(206, part.statusCode());
                assertArrayEquals(java.util.Arrays.copyOfRange(file.body(), 2, 11), part.body());
                var head = client.send(HttpRequest.newBuilder(local).HEAD().build(), bytes);
                assertEquals(0, head.body().length);
                assertEquals(file.body().length, head.headers().firstValueAsLong("Content-Length").orElseThrow());
                assertEquals(416, client.send(HttpRequest.newBuilder(local).header("Range", "bytes=9999999-").build(), bytes).statusCode());
                assertEquals(404, client.send(HttpRequest.newBuilder(URI.create(origin + "/d/" + "a".repeat(43))).build(), bytes).statusCode());
                var probe = client.send(HttpRequest.newBuilder(URI.create(origin + "/d/" + "0".repeat(43))).HEAD().build(), bytes);
                assertEquals(404, probe.statusCode());
                assertTrue(probe.headers().firstValue("Cache-Control").orElseThrow().contains("no-store"));
            }
            Format output = Format.valueOf(expected);
            assertEquals(output.mime, file.headers().firstValue("Content-Type").orElseThrow());
            assertTrue(file.headers().firstValue("Content-Disposition").orElseThrow().endsWith("." + output.extension() + "\""));
            switch (output) {
                case MP3 -> {
                    var tags = new String(file.body(), java.nio.charset.StandardCharsets.ISO_8859_1);
                    assertTrue(tags.startsWith("ID3") && tags.contains("TIT2") && tags.contains("TPE1"));
                }
                case MP4 -> assertEquals("ftyp", new String(file.body(), 4, 4));
                case JSON -> assertEquals("test", mapper.readTree(file.body()).get("author_name").asString());
                case TXT -> assertEquals("@test\nПривет", new String(file.body(), java.nio.charset.StandardCharsets.UTF_8));
                case ZIP -> {
                    try (var zip = new ZipInputStream(new ByteArrayInputStream(file.body()))) {
                        var names = link.contains("tiktok.com") ? java.util.List.of("01-photo.jpg", "02-photo.webp")
                                : java.util.List.of("01-photo.jpg", "02-video.mp4", "03-photo.png", "04-video.mp4");
                        for (String name : names) {
                            assertEquals(name, zip.getNextEntry().getName());
                            assertEquals(12, zip.readAllBytes().length);
                        }
                        assertNull(zip.getNextEntry());
                    }
                }
            }
        }
    }
}
