package com.gluttony;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.concurrent.TimeUnit;

record BundledTool(Path executable, String startupCheck) {
    BundledTool(Path executable) {
        this(executable, "SKIPPED");
    }

    BundledTool checkYtDlp() throws InterruptedException {
        try {
            long started = System.nanoTime();
            verify("--ignore-config", "--version");
            System.getLogger(BundledTool.class.getName()).log(System.Logger.Level.INFO,
                    "timing ytDlpVersionMs=" + (System.nanoTime() - started) / 1_000_000);
            return new BundledTool(executable, "OK");
        } catch (IOException e) {
            System.getLogger(BundledTool.class.getName()).log(System.Logger.Level.WARNING,
                    "yt-dlp startup check failed, API will stay available: " + e.getMessage());
            return new BundledTool(executable, "FAILED");
        }
    }

    static BundledTool resolve(Path home, String tool, String configured) {
        String name = System.getProperty("os.name").startsWith("Windows") ? tool + ".exe" : tool;
        Path path = configured.isBlank() ? home.resolve("bin").resolve(name) : Path.of(configured);
        return new BundledTool(path.toAbsolutePath().normalize());
    }

    void verify(String... arguments) throws IOException, InterruptedException {
        if (!Files.isRegularFile(executable) || !Files.isExecutable(executable)) {
            throw new IOException("Missing or non-executable tool: " + executable);
        }
        var builder = new ProcessBuilder(executable.toString());
        builder.command().addAll(java.util.List.of(arguments));
        Path log = Files.createTempFile("gluttony-version-", ".log");
        try {
            Process process = builder.redirectErrorStream(true).redirectOutput(log.toFile()).start();
            try {
                if (!process.waitFor(30, TimeUnit.SECONDS)) {
                    throw new IOException(executable + " timed out after 30 seconds");
                }
                try (var reader = Files.newInputStream(log)) {
                    String output = new String(reader.readNBytes(4096), java.nio.charset.StandardCharsets.UTF_8).strip();
                    if (process.exitValue() != 0) {
                        throw new IOException(executable + " exited with code " + process.exitValue() + ": " + output);
                    }
                    System.getLogger(BundledTool.class.getName()).log(System.Logger.Level.INFO,
                            output.lines().findFirst().orElse("OK") + " (" + executable + ")");
                }
            } finally {
                if (process.isAlive()) {
                    process.descendants().forEach(ProcessHandle::destroyForcibly);
                    process.destroyForcibly().waitFor();
                }
            }
        } finally {
            Files.deleteIfExists(log);
        }
    }
}
