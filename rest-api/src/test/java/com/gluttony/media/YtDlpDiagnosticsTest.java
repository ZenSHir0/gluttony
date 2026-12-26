package com.gluttony.media;

import java.io.ByteArrayInputStream;
import java.nio.charset.StandardCharsets;
import org.junit.jupiter.api.Test;
import static org.junit.jupiter.api.Assertions.assertEquals;

class YtDlpDiagnosticsTest {
    private String reason(String text) {
        var diagnostics = new YtDlpDiagnostics();
        diagnostics.drain(new ByteArrayInputStream(text.getBytes(StandardCharsets.UTF_8)));
        return diagnostics.reason();
    }

    @Test
    void retainsLastErrorAndNeverEchoesInput() {
        assertEquals("HTTP_429", reason("HTTP Error 403 " + "x".repeat(200000)
                + " HTTP Error 404\nERROR: HTTP Error 429: https://example.com/?token=secret"));
        assertEquals("UNCLASSIFIED", reason("Cookie: private\nAuthorization: Bearer abc"));
        assertEquals("NO_STDERR", reason(""));
        assertEquals("FORMAT_UNAVAILABLE", reason("ERROR: Requested format is not available"));
        assertEquals("DNS_FAILED", reason("Temporary failure in name resolution"));
        assertEquals("DISK_FULL", reason("No space left on device"));
    }
}
