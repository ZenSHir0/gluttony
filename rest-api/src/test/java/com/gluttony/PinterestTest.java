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
    void sharedPinUsesCanonicalUrlWithoutInviteParameters() throws Exception {
        var fixture = extractor("""
                <script>{"entityId":"123456789","imageLargeUrl":"https://i.pinimg.com/a.jpg"}</script>
                """);
        URI shared = URI.create("https://www.pinterest.ru/pin/123456789/sent/?invite_code=test&sender=42");
        var ex = new PinterestExtractor(fixture.transport(), uri -> switch (uri.getHost()) {
            case "pin.it" -> URI.create("https://api.pinterest.com/url_shortener/abc/redirect/");
            case "api.pinterest.com" -> shared;
            default -> fail("Should fetch the canonical pin directly");
        });
        assertTrue(ex.supports(shared));
        assertTrue(ex.supports(URI.create("https://ru.pinterest.com/pin/123456789/sent/")));
        assertFalse(ex.supports(URI.create("https://ru.pinterest.com/pin/123456789/sent/other")));
        assertEquals(Format.ZIP, ex.fetch(URI.create("https://pin.it/abc"), dir, null).format());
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
