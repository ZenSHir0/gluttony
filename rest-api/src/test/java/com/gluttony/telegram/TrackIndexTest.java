package com.gluttony.telegram;

import java.net.URI;
import java.nio.file.Path;
import java.util.stream.IntStream;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import static org.junit.jupiter.api.Assertions.*;

class TrackIndexTest {
    @Test
    @org.junit.jupiter.api.condition.EnabledIfSystemProperty(named = "test.ytdlp", matches = ".+")
    void cancelledRequestCannotMixWithNextQuery(@TempDir Path temp) throws Exception {
        var plugin = temp.resolve("metadata/yt_dlp_plugins/extractor/metadata.py");
        java.nio.file.Files.createDirectories(plugin.getParent());
        java.nio.file.Files.writeString(plugin, """
                import sys, json, os, time
                from yt_dlp.extractor.soundcloud import SoundcloudSearchIE
                class MetadataIE(SoundcloudSearchIE, plugin_name="metadata"):
                    def _real_extract(self, url):
                        for line in sys.stdin.buffer:
                            limit, term = json.loads(line)
                            print(json.dumps(dict(pid=os.getpid(), title=term)), flush=True)
                            if term == "first": time.sleep(0.5)
                            print("DONE", flush=True)
                        return self.playlist_result([])
                __all__ = []
                """);
        try (var worker = new SearchWorker(Path.of(System.getProperty("test.ytdlp")), temp)) {
            var file = temp.resolve("rows");
            var first = new java.util.concurrent.FutureTask<>(() -> worker.find(file, 20, "first"));
            var thread = Thread.ofPlatform().start(first);
            for (int i = 0; i < 500 && (!java.nio.file.Files.exists(file) || java.nio.file.Files.size(file) == 0); i++)
                Thread.sleep(20);
            String firstRow = java.nio.file.Files.readString(file);
            assertTrue(first.cancel(true));
            thread.join();
            assertTrue(worker.find(file, 20, "second"));
            assertEquals(firstRow.replace("first", "second"), java.nio.file.Files.readString(file));
        }
    }

    @Test void prefixMatchAndFileIdsSurviveRestart(@TempDir Path temp) {
        String dir = temp.toString();
        var rows = IntStream.rangeClosed(1, 1000).mapToObj(i ->
                new SoundCloudSearch.Track(URI.create("https://soundcloud.com/demo/" + i),
                        "Мелодия " + i, "Alice", true, Integer.toString(i), "cc0")).toList();
        try (var db = TrackIndex.open(dir, "123")) {
            assertNotNull(db);
            db.save(rows);
            db.remember("1", "telegram-id");
        }
        try (var db = TrackIndex.open(dir, "123"); var other = TrackIndex.open(dir, "456")) {
            assertNotNull(db);
            assertEquals("telegram-id", db.file("1"));
            assertNull(other.file("1"));
            assertTrue(db.search(" '* -- ").isEmpty());
            assertEquals(20, db.search("МЕЛОД ali").size());
            assertEquals(1, db.search("alice мелодия 1000").size());
            db.save(java.util.List.of(new SoundCloudSearch.Track(rows.getLast().url(), "x", "y", false, "1000", "NA")));
            assertTrue(db.search("1000").isEmpty());
            long start = System.nanoTime();
            for (int i = 0; i < 100; i++) assertEquals(20, db.search("ali мел").size());
            System.out.println("ftsAvgUs=" + (System.nanoTime() - start) / 100000);
        }
    }
}
