package com.gluttony;

import com.gluttony.core.ExtractionException;
import com.gluttony.core.Format;
import com.gluttony.tiktok.TikTokExtractor;
import com.gluttony.tiktok.TikTokPhotos;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import java.io.ByteArrayInputStream;
import java.net.URI;
import java.nio.file.Path;
import java.util.zip.ZipFile;
import static com.gluttony.core.ExtractionException.Reason.*;
import static org.junit.jupiter.api.Assertions.*;

class TikTokTest {
    @TempDir Path dir;
    private static final URI POST = URI.create("https://www.tiktok.com/@demo/photo/123");

    private TikTokExtractor fixture(String html) {
        var photos = new TikTokPhotos(uri -> {
            if (uri.getHost().equals("www.tiktok.com")) return new ByteArrayInputStream(html.getBytes());
            assertEquals("p16.tiktokcdn.com", uri.getHost());
            return new ByteArrayInputStream("RIFF1234WEBP".getBytes());
        }, uri -> URI.create("https://tiktok.com.example.org/@demo/photo/123"));
        return new TikTokExtractor((d, args, phase) -> fail("Unexpected video extraction"), "", photos);
    }

    @Test
    void reportsRegionalRestriction() {
        var extractor = fixture("""
            <script id="__UNIVERSAL_DATA_FOR_REHYDRATION__">
            {"__DEFAULT_SCOPE__":{"webapp.video-detail":{"statusCode":10204,"statusMsg":"ru_cross_border_block,ru_watch_video"}}}
            </script>
            """);
        assertEquals(REGION_BLOCKED, assertThrows(ExtractionException.class,
                () -> extractor.fetch(POST, dir, Format.ZIP)).reason());
    }

    @Test
    void rejectsRedirectOutsideTikTok() {
        assertEquals(LOOKUP_FAILED, assertThrows(ExtractionException.class, () ->
                fixture("").fetch(URI.create("https://vm.tiktok.com/short/"), dir, null)).reason());
    }

    @Test
    void handlesSinglePhotoWithAlternateCdn() throws Exception {
        var extractor = fixture("""
            <script id="SIGI_STATE">{"ItemModule":{"123":{"id":"123","imagePost":{"images":[
              {"displayImage":{"urlList":["https://p16.tiktokcdn.com.invalid/a","https://p16.tiktokcdn.com/b"]}}
            ]}}}}</script>
            """);
        try (var zip = new ZipFile(extractor.extract(POST, dir, Format.ZIP).toFile())) {
            assertEquals(1, zip.size());
            assertNotNull(zip.getEntry("01-photo.webp"));
        }
    }

    @Test
    void rejectsPartialPost() {
        var extractor = fixture("""
            <script id="SIGI_STATE">{"ItemModule":{"123":{"id":"123","imagePost":{"imageCount":2,
              "images":[{"imageURL":{"urlList":["https://p16.tiktokcdn.com/a"]}}]}}}}</script>
            """);
        assertEquals(NO_MEDIA, assertThrows(ExtractionException.class,
                () -> extractor.fetch(POST, dir, Format.ZIP)).reason());
    }
}
