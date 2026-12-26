package com.gluttony;

import org.junit.jupiter.api.Test;
import java.io.IOException;
import java.nio.file.Path;
import static org.junit.jupiter.api.Assertions.*;

class BundledToolTest {
    private final Path java = Path.of(System.getProperty("java.home"), "bin",
            System.getProperty("os.name").startsWith("Windows") ? "java.exe" : "java");

    @Test
    void failingProcessReportsExitAndStderr() {
        IOException error = assertThrows(IOException.class, () -> new BundledTool(java).verify("--gluttony-invalid"));
        assertTrue(error.getMessage().contains("exited with code"));
        assertTrue(error.getMessage().contains("--gluttony-invalid"));
    }

    @Test
    void failedYtDlpDoesNotBlockApi() throws Exception {
        var tool = new BundledTool(java).checkYtDlp();
        var health = new HealthController(tool).health();
        assertEquals("UP", health.get("status"));
        assertEquals("FAILED", health.get("ytDlpStartup"));
    }
}
