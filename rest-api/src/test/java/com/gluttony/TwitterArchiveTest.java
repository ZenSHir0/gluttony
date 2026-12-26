package com.gluttony;

import com.gluttony.core.ExtractionException;
import com.gluttony.twitter.TwitterArchive;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.zip.ZipFile;
import static com.gluttony.core.ExtractionException.Reason.*;
import static org.junit.jupiter.api.Assertions.*;

class TwitterArchiveTest {
    @TempDir Path dir;

    private TwitterArchive archive(String media) {
        return new TwitterArchive(uri -> {
            if (uri.getHost().equals("api.fxtwitter.com")) {
                return new ByteArrayInputStream(("{\"tweet\":{\"id\":\"123\",\"media\":" + media + "}}").getBytes());
            }
            if (uri.getPath().equals("/fail")) throw new IOException("CDN unavailable");
            assertEquals("pbs.twimg.com", uri.getHost());
            return new ByteArrayInputStream("RIFF1234WEBP".getBytes());
        });
    }

    @Test
    void photosOnlyWithoutAllField() throws Exception {
        var archive = archive("""
            {"photos":[{"type":"photo","url":"https://pbs.twimg.com/1"},
                       {"type":"photo","url":"https://pbs.twimg.com/2"}]}
            """);
        try (var zip = new ZipFile(archive.download("123", dir).toFile())) {
            assertEquals(2, zip.size());
            assertNotNull(zip.getEntry("02-photo.webp"));
        }
    }

    @Test
    void deletesIncompleteZip() {
        var archive = archive("""
            {"all":[{"type":"photo","url":"https://pbs.twimg.com/1"},
                    {"type":"photo","url":"https://pbs.twimg.com/fail"}]}
            """);
        var failure = assertThrows(ExtractionException.class, () -> archive.download("123", dir));
        assertEquals(DOWNLOAD_FAILED, failure.reason());
        assertFalse(Files.exists(dir.resolve("attachments.zip")));
    }

    @Test
    void rejectsInvalidMetadataBeforeDownloading() {
        assertEquals(NO_MEDIA, failure("{}"));
        assertEquals(LOOKUP_FAILED, failure("""
            {"all":[{"type":"photo","url":"https://pbs.twimg.com.example.org/test.jpg"}]}
            """));
        assertEquals(TRACK_NOT_ALLOWED, failure("""
            {"videos":[{"type":"video","url":"https://video.twimg.com/test.mp4"}]}
            """));
    }

    private ExtractionException.Reason failure(String media) {
        return assertThrows(ExtractionException.class, () -> archive(media).download("123", dir)).reason();
    }
}
