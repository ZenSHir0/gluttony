package com.gluttony;

import com.gluttony.core.ExtractionException;
import com.gluttony.core.Format;
import com.gluttony.media.YtDlpRunner;
import com.gluttony.processing.Mp3Encoder;
import com.gluttony.soundcloud.SoundCloudExtractor;
import com.gluttony.youtube.YouTubeExtractor;
import com.sun.net.httpserver.HttpServer;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfSystemProperty;
import org.junit.jupiter.api.io.TempDir;
import java.net.InetSocketAddress;
import java.net.URI;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import static org.junit.jupiter.api.Assertions.*;

class MediaPipelineTest {
    @TempDir Path temp;
    private final String ffmpeg = System.getProperty("gluttony.ffmpeg");

    private void run(String... args) throws Exception {
        var command = new ArrayList<>(List.of(ffmpeg, "-nostdin", "-v", "error"));
        command.addAll(List.of(args));
        assertEquals(0, new ProcessBuilder(command).directory(temp.toFile()).inheritIO().start().waitFor());
    }

    @Test
    void searchHitRechecksIdentityAndLicenseInOnePass() throws Exception {
        var url = URI.create("https://soundcloud.com/test/tone");
        var calls = new java.util.concurrent.atomic.AtomicInteger();
        var sc = new SoundCloudExtractor((dir, args, phase) -> {
            calls.incrementAndGet();
            assertEquals("extractor_key=Soundcloud & id=123 & license=cc-zero", args.get(args.indexOf("--match-filter")+1));
            assertEquals(url.toString(), args.getLast());
            assertTrue(args.contains("--write-thumbnail") && args.contains("matched.txt"));
            // Simulate yt-dlp filtering a changed license, with exit code zero.
        }, ffmpeg);
        assertThrows(ExtractionException.class, () -> sc.remember(url, "123", "NA"));
        assertThrows(ExtractionException.class, () -> sc.remember(url, "123 & x", "cc-zero"));
        sc.remember(url, "123", "cc-zero");
        assertEquals(ExtractionException.Reason.TRACK_NOT_ALLOWED,
                assertThrows(ExtractionException.class, () -> sc.extract(url, temp, Format.MP3)).reason());
        assertEquals(1, calls.get());
    }

    @Test
    void preservesEmbeddedCoverWithoutSeparateThumbnail() throws Exception {
        run("-f", "lavfi", "-i", "sine=frequency=550:duration=0.1",
                "-f", "lavfi", "-i", "color=red:s=64x64:d=0.1",
                "-map", "0:a", "-map", "1:v", "-frames:v", "1", "-c:v", "mjpeg",
                "-disposition:v", "attached_pic", "original.mp3");
        var result = new Mp3Encoder(ffmpeg).encode(temp.resolve("original.mp3"), temp);
        run("-i", "original.mp3", "-map", "0:a", "-c:a", "copy", "-f", "hash", "before.hash");
        run("-i", result.toString(), "-map", "0:a", "-c:a", "copy", "-f", "hash", "after.hash");
        assertEquals(Files.readString(temp.resolve("before.hash")), Files.readString(temp.resolve("after.hash")));
        assertTrue(Files.isRegularFile(temp.resolve("cover.jpg")));
        run("-i", result.toString(), "-map", "0:v:0", "-frames:v", "1", "restored.png");
        assertEquals(320, javax.imageio.ImageIO.read(temp.resolve("restored.png").toFile()).getWidth());
    }

    @Test
    @EnabledIfSystemProperty(named = "test.ytdlp", matches = ".+")
    void reportsHttpFailureWithoutPrivateUrl() throws Exception {
        var server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/", exchange -> {
            try (exchange) {
                exchange.sendResponseHeaders(403, -1);
            }
        });
        server.start();
        try {
            var runner = YtDlpRunner.process(System.getProperty("test.ytdlp"));
            String url = "http://127.0.0.1:" + server.getAddress().getPort() + "/private?token=secret";
            var error = assertThrows(ExtractionException.class, () -> runner.run(temp,
                    List.of("--proxy", "", "--retries", "0", "--", url), ExtractionException.Reason.DOWNLOAD_FAILED));
            assertEquals(ExtractionException.Reason.DOWNLOAD_FAILED, error.reason());
            assertTrue(error.diagnostic().matches("yt-dlp failed stage=download exit=[1-9][0-9]* reason=HTTP_403"),
                    error.diagnostic());
        } finally {
            server.stop(0);
        }
    }

    @Test
    void refusesSilentMp4() throws Exception {
        run("-f", "lavfi", "-i", "color=s=64x64:d=0.5", "-c:v", "mpeg4", "silent.mp4");
        var extractor = new YouTubeExtractor((dir, args, phase) -> {
            assertFalse(args.contains("--simulate"));
            Files.copy(temp.resolve("silent.mp4"), dir.resolve("video.mp4"));
        }, ffmpeg);
        var error = assertThrows(ExtractionException.class, () -> extractor.fetch(
                URI.create("https://youtu.be/abcd_123-45"), temp, Format.MP4));
        assertEquals(ExtractionException.Reason.AUDIO_MISSING, error.reason());
    }

    @Test
    @EnabledIfSystemProperty(named = "test.ytdlp", matches = ".+")
    void realToolsMergeAndEncodeLocalFixtures() throws Exception {
        run("-f", "lavfi", "-i", "color=s=64x64:d=1", "-c:v", "mpeg4", "picture.mp4");
        run("-f", "lavfi", "-i", "sine=frequency=440:duration=1", "-c:a", "aac", "tone.m4a");
        run("-f", "lavfi", "-i", "color=c=red:s=640x640", "-frames:v", "1", "art.jpg");
        var server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        var refusals = new java.util.concurrent.atomic.AtomicInteger();
        server.createContext("/unavailable.mp4", exchange -> {
            try (exchange) {
                refusals.incrementAndGet();
                exchange.sendResponseHeaders(403, -1);
            }
        });
        for (String file : List.of("picture.mp4", "tone.m4a", "art.jpg")) {
            byte[] data = Files.readAllBytes(temp.resolve(file));
            server.createContext("/" + file, exchange -> {
                try (exchange) {
                    exchange.sendResponseHeaders(200, data.length);
                    exchange.getResponseBody().write(data);
                }
            });
        }
        server.start();
        try {
            int port = server.getAddress().getPort();
            var video = new YouTubeExtractor(local("Youtube", "abcd_123-45", port), ffmpeg);
            Path mp4 = video.extract(URI.create("https://youtu.be/abcd_123-45"), Files.createDirectory(temp.resolve("v")), Format.MP4);
            assertTrue(refusals.get() > 0);
            assertEquals("136+140", Files.readString(temp.resolve("v/selected.txt")).strip());
            assertTrue(Files.exists(temp.resolve("v/resolved.txt")));
            assertEquals("abcd_123-45", Files.readString(temp.resolve("v/matched.txt")).strip());
            assertEquals("Local title", Files.readString(temp.resolve("v/title.txt")).strip());
            Path denied = Files.createDirectory(temp.resolve("denied"));
            var restricted = new YouTubeExtractor(local("Youtube", "abcd_123-45", port, "unknown"), ffmpeg);
            assertEquals(ExtractionException.Reason.TRACK_NOT_ALLOWED, assertThrows(ExtractionException.class,
                    () -> restricted.extract(URI.create("https://www.youtube.com/watch?v=abcd_123-45"), denied, Format.MP4)).reason());
            assertFalse(Files.exists(denied.resolve("video.mp4")));
            var audio = new SoundCloudExtractor(local("Soundcloud", "123", port), ffmpeg);
            URI permalink = URI.create("https://soundcloud.com/test/tone");
            audio.remember(permalink, "123", "cc0");
            Path hit = Files.createDirectory(temp.resolve("search"));
            assertTrue(Files.size(audio.extract(permalink, hit, Format.MP3)) > 0);
            assertEquals("123", Files.readString(hit.resolve("matched.txt")).strip());
            assertEquals("Local artist", Files.readString(hit.resolve("artist.txt")).strip());
            assertEquals("Local title", Files.readString(hit.resolve("title.txt")).strip());
            assertTrue(Files.size(hit.resolve("artwork.jpg")) > 0);
            Path dir = Files.createDirectory(temp.resolve("a"));
            Path source = audio.extract(URI.create("https://soundcloud.com/test/other"), dir, Format.MP3);
            Path mp3 = new Mp3Encoder(ffmpeg).encode(source, dir);
            assertTrue(Files.size(dir.resolve("cover.jpg")) < 200000);
            run("-i", mp3.toString(), "-map", "0:v:0", "-frames:v", "1", "embedded.png");
            assertEquals(320, javax.imageio.ImageIO.read(temp.resolve("embedded.png").toFile()).getWidth());
            for (Path media : List.of(mp4, mp3)) {
                run("-i", media.toString(), "-map", "0:a:0", "-ar", "8000", "-f", "s16le", "-y", "samples.raw");
                byte[] samples = Files.readAllBytes(temp.resolve("samples.raw"));
                assertTrue(samples.length > 12000);
                assertFalse(java.util.Arrays.equals(samples, new byte[samples.length]));
            }
            assertEquals("Local artist", Files.readString(dir.resolve("artist.txt")).strip());
            assertEquals("Local title", Files.readString(dir.resolve("title.txt")).strip());
        } finally {
            server.stop(0);
        }
    }

    @Test
    @EnabledIfSystemProperty(named = "test.ytdlp", matches = ".+")
    void selectsSmallerVideoBeforeDownloadingAndKeepsAudio() throws Exception {
        var runner = YtDlpRunner.process(System.getProperty("test.ytdlp"));
        for (long size : new long[]{595_000_000L, 42_000_000L, 900_000_000L}) {
            var video = new YouTubeExtractor((dir, args, phase) -> {
                String selector = args.get(args.indexOf("--format") + 1);
                Files.writeString(dir.resolve("formats.json"), """
                    {"id":"abcd_123-45","title":"Test","extractor":"Youtube","extractor_key":"Youtube","license":"cc0",
                     "formats":[
                     {"url":"http://127.0.0.1/a.m4a","ext":"m4a","format_id":"140","acodec":"aac","vcodec":"none","filesize":30400000},
                     {"url":"http://127.0.0.1/s.mp4","ext":"mp4","format_id":"136","vcodec":"avc1","acodec":"none","width":1280,"height":720,"fps":30,"vbr":703,"filesize":%d},
                     {"url":"http://127.0.0.1/low.mp4","ext":"mp4","format_id":"231","vcodec":"avc1","acodec":"none","width":854,"height":480,"fps":30,"tbr":1200},
                     {"url":"http://127.0.0.1/b.mp4","ext":"mp4","format_id":"137","vcodec":"avc1","acodec":"none","width":1920,"height":1080,"fps":30,"vbr":2533,"filesize":%d},
                     {"url":"http://127.0.0.1/hls.mp4","ext":"mp4","format_id":"311","vcodec":"avc1","acodec":"none","width":1920,"height":1080,"fps":60,"vbr":4000},
                     {"url":"http://127.0.0.1/c.mp4","ext":"mp4","format_id":"270","vcodec":"avc1","acodec":"none","width":1920,"height":1080,"fps":60,"vbr":4000,"filesize_approx":890000000}]}
                    """.formatted(size == 900_000_000L ? 700_000_000L : 165_000_000L, size));
                runner.run(dir, List.of("--simulate", "--print", "format_id", "--format", selector,
                        "--load-info-json", "formats.json"), ExtractionException.Reason.LOOKUP_FAILED);
                String expected = size == 900_000_000L ? "231+140" : size > 500_000_000L ? "136+140" : "137+140";
                assertEquals(expected, Files.readString(dir.resolve("track.txt")).strip());
                throw new InterruptedException("simulation finished");
            }, ffmpeg);
            assertThrows(InterruptedException.class, () -> video.extract(URI.create("https://youtu.be/abcd_123-45"), temp, Format.MP4));
        }
    }

    private YtDlpRunner local(String key, String id, int port) {
        return local(key, id, port, "cc0");
    }

    private YtDlpRunner local(String key, String id, int port, String license) {
        var real = YtDlpRunner.process(System.getProperty("test.ytdlp"));
        return (dir, args, failure) -> {
            Files.writeString(dir.resolve("fixture.json"), """
                {"id":"%s","extractor":"%s","extractor_key":"%s","license":"%s",
                 "thumbnails":[{"url":"http://127.0.0.1:%d/art.jpg"}],"title":"Local title","artist":"Local artist","formats":[
                 {"url":"http://127.0.0.1:%d/tone.m4a","ext":"m4a","format_id":"140","acodec":"aac","vcodec":"none","filesize":12000},
                 {"url":"http://127.0.0.1:%d/picture.mp4","ext":"mp4","format_id":"136","filesize":2000,"height":720,"acodec":"none","vcodec":"mpeg4"},
                 {"url":"http://127.0.0.1:%d/unavailable.mp4","ext":"mp4","format_id":"137","filesize":3000,"height":1080,"acodec":"none","vcodec":"mpeg4"}]}
                """.formatted(id, key, key, license, port, port, port, port));
            var options = new ArrayList<>(args.subList(0, args.indexOf("--")));
            options.addAll(List.of("--load-info-json", "fixture.json"));
            real.run(dir, options, failure);
        };
    }
}
