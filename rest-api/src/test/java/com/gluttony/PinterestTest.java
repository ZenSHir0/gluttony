package com.gluttony;

import com.gluttony.core.ExtractionException;
import com.gluttony.core.Format;
import com.gluttony.pinterest.PinterestExtractor;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import java.io.ByteArrayInputStream;
import java.net.URI;
import java.nio.file.Path;
import java.util.zip.ZipFile;
import static org.junit.jupiter.api.Assertions.*;

class PinterestTest {
    @TempDir Path dir;
    private static final URI PIN = URI.create("https://www.pinterest.com/pin/123456789/");

    private PinterestExtractor extractor(String html) {
        return new PinterestExtractor(uri -> {
            if (uri.equals(PIN)) return new ByteArrayInputStream(html.getBytes());
            assertTrue(uri.getHost().endsWith(".pinimg.com"));
            return new ByteArrayInputStream((uri.getPath().endsWith(".mp4") ? "0000ftypisom" : "RIFF1234WEBP").getBytes());
        }, uri -> uri.getHost().equals("pin.it")
                ? URI.create("https://api.pinterest.com/url_shortener/abc/redirect/") : PIN);
    }

    @Test
    void personalLinkResolvesEvenWhenShortDomainIsUnavailable() throws Exception {
        var ex = new PinterestExtractor(uri -> {
            if (uri.getHost().equals("i.pinimg.com")) return new ByteArrayInputStream("RIFF1234WEBP".getBytes());
            assertEquals("https://www.pinterest.com/pin/636977941056313647/", uri.toString());
            return new ByteArrayInputStream("""
                    <script>{"entityId":"636977941056313647","imageLargeUrl":"https://i.pinimg.com/a.jpg"}</script>
                    """.getBytes());
        }, uri -> {
            assertEquals("https://api.pinterest.com/url_shortener/puC0wwUaY/redirect/", uri.toString());
            return URI.create("https://www.pinterest.ru/pin/636977941056313647/sent/?invite_code=test&sender=42");
        });
        assertEquals(Format.ZIP, ex.fetch(URI.create("https://pin.it/puC0wwUaY"), dir, null).format());
    }

    @Test
    void sharedPinUsesCanonicalUrlWithoutInviteParameters() throws Exception {
        var fixture = extractor("""
                <script>{"entityId":"123456789","imageLargeUrl":"https://i.pinimg.com/a.jpg"}</script>
                """);
        URI shared = URI.create("https://www.pinterest.ru/pin/123456789/sent/?invite_code=test&sender=42");
        var calls = new java.util.concurrent.atomic.AtomicInteger();
        var ex = new PinterestExtractor(fixture.transport(), uri -> {
            if (calls.getAndIncrement() == 0) throw new java.io.IOException("Direct lookup unavailable");
            return switch (uri.getHost()) {
            case "pin.it" -> URI.create("https://api.pinterest.com/url_shortener/abc/redirect/");
            case "api.pinterest.com" -> shared;
            default -> fail("Should fetch the canonical pin directly");
            };
        });
        assertTrue(ex.supports(shared));
        assertTrue(ex.supports(URI.create("https://ru.pinterest.com/pin/123456789/sent/")));
        assertFalse(ex.supports(URI.create("https://ru.pinterest.com/pin/123456789/sent/other")));
        assertEquals(Format.ZIP, ex.fetch(URI.create("https://pin.it/abc"), dir, null).format());
    }

    @Test
    void relayRepinSelectsRequestedImageDespiteDifferentCanonicalPin() throws Exception {
        String html = """
                <meta property="og:url" content="https://id.pinterest.com/pin/899875569335822249/">
                <script>window.__PWS_RELAY_REGISTER_COMPLETED_REQUEST__("%7Bkey%7D", {"data":[
                {"entityId":"899875569335822249","imageLargeUrl":"https://i.pinimg.com/wrong.jpg"},
                {"entityId":"123456789","images_736x":{"url":"https://i.pinimg.com/right.jpg"}}]});</script>
                """;
        var fixture = extractor(html);
        var ex = new PinterestExtractor(uri -> {
            if (!uri.equals(PIN)) assertEquals("/right.jpg", uri.getPath());
            return fixture.transport().open(uri);
        }, uri -> fail());
        assertEquals(Format.ZIP, ex.fetch(PIN, dir, null).format());
    }

    @Test
    void retriesIncompletePageThenUsesMatchingAppLink() throws Exception {
        var attempts = new java.util.concurrent.atomic.AtomicInteger();
        var fixture = extractor("""
                <link href="ios-app://429047995/pinterest/pin/123456789" rel="alternate">
                <meta property="og:image" content="https://i.pinimg.com/photo.jpg">
                """);
        var ex = new PinterestExtractor(uri -> {
            if (uri.equals(PIN) && attempts.incrementAndGet() < 3)
                return new ByteArrayInputStream("<meta property='og:image' content='https://i.pinimg.com/wrong.jpg'>".getBytes());
            return fixture.transport().open(uri);
        }, uri -> fail());
        assertEquals(Format.ZIP, ex.fetch(PIN, dir, null).format());
        assertEquals(3, attempts.get());
    }

    @Test
    void shortPinAndCarousel() throws Exception {
        var ex = extractor("""
                <script>{"pin":{"id":"123456789","carousel_data":{"carousel_slots":[
                  {"images":{"orig":{"url":"https://i.pinimg.com/1.jpg"}}},
                  {"images":{"orig":{"url":"https://i.pinimg.com/2.jpg"}}}]}}}</script>
                """);
        var result = ex.fetch(URI.create("https://pin.it/abc"), dir, null);
        assertEquals(Format.ZIP, result.format());
        try (var zip = new ZipFile(result.file().toFile())) {
            assertEquals(2, zip.size());
        }
    }

    @Test
    void photoAndVideo() throws Exception {
        assertEquals(Format.ZIP, extractor("""
                <script>{"entityId":"123456789","imageLargeUrl":"https://i.pinimg.com/a.jpg"}</script>
                """).fetch(PIN, dir, null).format());
        String video = """
                <script>{"entityId":"123456789","description":"CC0","videos":{"videoList":{
                  "720":{"url":"https://v1.pinimg.com/a.mp4","width":720}}}}</script>
                """;
        assertEquals(Format.MP4, extractor(video).fetch(PIN, dir, null).format());
        assertEquals(ExtractionException.Reason.TRACK_NOT_ALLOWED, assertThrows(ExtractionException.class,
                () -> extractor(video.replace("CC0","")).fetch(PIN, dir, null)).reason());
    }

    @Test
    void linkedVideoObjectWinsOverImageInSameScript() throws Exception {
        var ex = extractor("""
                <script type="application/ld+json">[
                {"id":"123456789","images_736x":{"url":"https://i.pinimg.com/poster.jpg"}},
                {"@type":"VideoObject","mainEntityOfPage":{"@id":"https://www.pinterest.com/pin/123456789/"},
                "description":"CC0","contentUrl":"https://v1.pinimg.com/clip.mp4"}]</script>
                """);
        assertEquals(Format.MP4, ex.fetch(PIN, dir, null).format());
    }

    @Test
    void laterStoryVideoWinsOverPosterAndOtherPins() throws Exception {
        var fixture = extractor("""
                <script>{"entityId":"123456789","imageLargeUrl":"https://i.pinimg.com/poster.jpg"}</script>
                <script>[{"id":"987654321","videoUrl":"https://v1.pinimg.com/wrong.mp4"},
                  {"id":"123456789","description":"CC0","storyPinData":{"pages":[{"blocks":[
                    {"video":{"videoList":{"low":{"url":"https://v1.pinimg.com/low.mp4","width":320},
                    "high":{"url":"https://v1.pinimg.com/high.mp4?token=123","width":720}}}}]}]}}]</script>
                """);
        var ex = new PinterestExtractor(uri -> {
            if (!uri.equals(PIN)) assertEquals("/high.mp4", uri.getPath());
            return fixture.transport().open(uri);
        }, uri -> fail());
        assertEquals(Format.MP4, ex.fetch(PIN, dir, null).format());
    }

    @Test
    void usesPinDetailForVideoMarkerWithoutStream() throws Exception {
        var fixture = extractor("""
                <script>{"entityId":"123456789","isVideo":true,"imageLargeUrl":"https://i.pinimg.com/poster.jpg"}</script>
                """);
        var ex = new PinterestExtractor(uri -> {
            if (uri.getPath().equals("/resource/PinResource/get/")) {
                assertEquals("www.pinterest.com", uri.getHost());
                assertTrue(uri.getQuery().contains("123456789"));
                return new ByteArrayInputStream("""
                        {"resource_response":{"data":{"id":"123456789","description":"Public Domain",
                          "story_pin_data":{"pages":[{"blocks":[{"video":{"video_list":{
                            "v":{"url":"https://v1.pinimg.com/detail.mp4"}}}}]}]}}}}
                        """.getBytes());
            }
            if (!uri.equals(PIN)) assertEquals("/detail.mp4", uri.getPath());
            return fixture.transport().open(uri);
        }, uri -> fail());
        assertEquals(Format.MP4, ex.fetch(PIN, dir, null).format());
    }

    @Test
    void missingVideoDoesNotSendPosterOrAnotherPinsStream() {
        var ex = new PinterestExtractor(uri -> {
            if (uri.equals(PIN)) return new ByteArrayInputStream("""
                    <script>{"id":"123456789","is_video":true,"imageLargeUrl":"https://i.pinimg.com/poster.jpg"}</script>
                    """.getBytes());
            assertEquals("/resource/PinResource/get/", uri.getPath());
            return new ByteArrayInputStream("""
                    {"resource_response":{"data":{"id":"987654321","description":"CC0","videoUrl":"https://v1.pinimg.com/wrong.mp4"}}}
                    """.getBytes());
        }, uri -> fail());
        assertEquals(ExtractionException.Reason.NO_MEDIA,
                assertThrows(ExtractionException.class, () -> ex.fetch(PIN, dir, null)).reason());
    }

    @Test
    void rejectsUntrustedRedirectsAndMedia() {
        var ex = new PinterestExtractor(uri -> fail(), uri -> URI.create("https://localhost/pin/123456789/"));
        assertThrows(ExtractionException.class, () -> ex.fetch(URI.create("https://pin.it/abc"), dir, null));
        assertFalse(ex.supports(URI.create("https://pinterest.com.evil.test/pin/123456789/")));
        assertThrows(ExtractionException.class, () -> extractor("""
                <meta content="https://www.pinterest.com/pin/123456789/" property="og:url">
                <meta content="https://i.pinimg.com.evil.test/a" property="og:image">
                """).fetch(PIN, dir, null));
    }
}
