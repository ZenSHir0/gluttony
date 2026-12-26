package com.gluttony.core;

import org.junit.jupiter.api.Test;

import java.net.URI;
import java.nio.file.Path;
import java.util.List;

import static org.junit.jupiter.api.Assertions.*;

class ExtractorRegistryTest {
    private record Stub(String host) implements Extractor {
        public boolean supports(URI url) {
            return host.equalsIgnoreCase(url.getHost());
        }

        public Format defaultFormat() { return Format.MP3; }

        public Path extract(URI url, Path workDir, Format format) {
            throw new AssertionError("Routing must not start a download");
        }
    }

    private final Extractor soundCloud = new Stub("on.soundcloud.com");
    private final ExtractorRegistry registry = new ExtractorRegistry(List.of(new Stub("example.org"), soundCloud));

    @Test
    void selectsByHostWithoutDownloading() {
        assertSame(soundCloud, registry.resolve(URI.create("https://on.soundcloud.com/ovBMLZdiYCHEeofzrU")));
    }

    @Test
    void rejectsInvalidAndUnsupportedLinks() {
        for (String link : List.of("file:///tmp/test", "http://on.soundcloud.com/a",
                "https://on.soundcloud.com.example.org/a", "https://x@on.soundcloud.com/a",
                "https://on.soundcloud.com:8080/a", "/relative")) {
            assertThrows(IllegalArgumentException.class, () -> registry.resolve(URI.create(link)), link);
        }
    }
}
