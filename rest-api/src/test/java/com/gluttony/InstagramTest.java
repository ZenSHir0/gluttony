package com.gluttony;

import com.gluttony.core.ExtractionException;
import com.gluttony.core.Format;
import com.gluttony.instagram.InstagramExtractor;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import java.io.ByteArrayInputStream;
import java.net.URI;
import java.nio.file.Path;
import java.util.zip.ZipFile;
import static com.gluttony.core.ExtractionException.Reason.*;
import static org.junit.jupiter.api.Assertions.*;

class InstagramTest {
    @TempDir Path dir;

    private Path post(String data) throws Exception {
        var extractor = new InstagramExtractor((folder, args, reason) -> fail("Unexpected yt-dlp call"), "unused", uri -> {
            if (uri.getHost().equals("www.instagram.com")) {
                String html = uri.getPath().endsWith("/embed/captioned/")
                        ? "<script>{\"data\":{\"shortcode\":\"ABC\"," + data + "}}</script>" : "<html></html>";
                return new ByteArrayInputStream(html.getBytes());
            }
            assertEquals("pic.fbcdn.net", uri.getHost());
            return new ByteArrayInputStream("RIFF1234WEBP".getBytes());
        }, Format.ZIP);
        return extractor.extract(URI.create("https://instagram.com/p/ABC/"), dir, Format.ZIP);
    }

    @Test
    void photoUsesEmbedInsteadOfCroppedPreview() throws Exception {
        var ex = new InstagramExtractor((folder, args, reason) -> fail(), "unused", uri -> {
            if (uri.getPath().endsWith("/embed/")) return new ByteArrayInputStream("""
                    <div data-permalink="https://www.instagram.com/p/ABC/?utm_source=ig_embed" data-media-type="GraphImage">
                    <img class="EmbeddedMediaImage" alt="image" src="https://pic.fbcdn.net/a?q=1&amp;b=2"></div>
                    """.getBytes());
            if (uri.getHost().equals("www.instagram.com")) return new ByteArrayInputStream("""
                    <meta property="og:type" content="article">
                    <meta content="https://www.instagram.com/author/p/ABC/" property="og:url">
                    <meta property="og:image" content="https://pic.fbcdn.net/cropped">
                    """.getBytes());
            assertEquals("https://pic.fbcdn.net/a?q=1&b=2", uri.toString());
            return new ByteArrayInputStream("RIFF1234WEBP".getBytes());
        }, Format.ZIP);
        try (var zip = new ZipFile(ex.extract(URI.create("https://instagram.com/p/ABC/"), dir, Format.ZIP).toFile())) {
            assertEquals(1, zip.size());
        }
    }

    @Test
    void serverJsCarouselAfterCaptionedRedirect() throws Exception {
        String payload = """
                {"gql_data":{"shortcode_media":{"shortcode":"ABC","__typename":"GraphSidecar",
                "edge_media_to_caption":{"edges":[{"node":{"text":"CC0"}}]},
                "edge_sidecar_to_children":{"edges":[
                {"node":{"is_video":true,"video_url":"https://pic.fbcdn.net/movie1"}},
                {"node":{"is_video":true,"video_url":"https://pic.fbcdn.net/movie2"}}]}}}}
                """;
        String encoded = new tools.jackson.databind.ObjectMapper().writeValueAsString(payload);
        var ex = new InstagramExtractor((folder,args,reason) -> fail(), "unused", uri -> {
            if (uri.getPath().endsWith("/embed/captioned/")) throw new java.io.IOException("HTTP 302 from www.instagram.com");
            if (uri.getPath().endsWith("/embed/")) return new ByteArrayInputStream(
                    ("<script>requireLazy([],function(){s.handle({\"data\":[" + encoded
                            + "]});requireLazy([]);});</script>").getBytes());
            if (uri.getHost().equals("www.instagram.com")) return new ByteArrayInputStream(new byte[0]);
            assertTrue(uri.getPath().startsWith("/movie"));
            return new ByteArrayInputStream("0000ftypisom".getBytes());
        }, Format.ZIP);
        try (var zip = new ZipFile(ex.extract(URI.create("https://instagram.com/p/ABC/"), dir, Format.ZIP).toFile())) {
            assertEquals(2, zip.size());
            assertTrue(zip.stream().allMatch(entry -> entry.getName().endsWith(".mp4")));
        }
    }

    @Test
    void neverSendsArticlePreviewAsPhoto() {
        var ex = new InstagramExtractor((folder,args,reason) -> fail(), "unused", uri -> {
            assertEquals("www.instagram.com", uri.getHost());
            return new ByteArrayInputStream("""
                    <meta property="og:type" content="article">
                    <meta property="og:url" content="https://www.instagram.com/user/p/ABC/">
                    <meta property="og:image" content="https://pic.fbcdn.net/poster">
                    """.getBytes());
        }, Format.ZIP);
        var failure = assertThrows(ExtractionException.class, () ->
                ex.extract(URI.create("https://instagram.com/p/ABC/"), dir, Format.ZIP));
        assertEquals(LOOKUP_FAILED, failure.reason());
        assertTrue(failure.diagnostic().contains("embed=LOOKUP_FAILED"));
    }

    @Test
    void readsAllPhotosFromPublicEmbed() throws Exception {
        try (var zip = new ZipFile(post("""
            "edge_sidecar_to_children":{"count":2,"edges":[
              {"node":{"display_url":"https://pic.fbcdn.net/a"}},
              {"node":{"display_url":"https://pic.fbcdn.net/b"}}]}
            """).toFile())) {
            assertEquals(2, zip.size());
            assertNotNull(zip.getEntry("02-photo.webp"));
        }
    }

    @Test
    void rejectsIncompleteCarouselAndCoverOnly() {
        assertEquals(NO_MEDIA, failure("""
            "media_type":8,"display_url":"https://pic.fbcdn.net/cover"
            """));
        assertEquals(NO_MEDIA, failure("""
            "carousel_media_count":2,"carousel_media":[{"display_url":"https://pic.fbcdn.net/a"}]
            """));
    }

    @Test
    void rejectsUntrustedHostsAndUnmarkedVideo() {
        assertEquals(LOOKUP_FAILED, failure("""
            "display_url":"https://pic.cdninstagram.com.example.org/a"
            """));
        assertEquals(TRACK_NOT_ALLOWED, failure("""
            "video_url":"https://video.cdninstagram.com/movie"
            """));
    }

    private ExtractionException.Reason failure(String data) {
        return assertThrows(ExtractionException.class, () -> post(data)).reason();
    }
}
