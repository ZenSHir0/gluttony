package com.gluttony;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.concurrent.TimeUnit;

record BundledTool(Path executable) {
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
        Process process = builder.redirectError(ProcessBuilder.Redirect.INHERIT).start();
        try {
            if (!process.waitFor(30, TimeUnit.SECONDS) || process.exitValue() != 0) {
                throw new IOException("Failed to run " + executable);
            }
            String version = process.inputReader().readLine();
            System.getLogger(BundledTool.class.getName()).log(System.Logger.Level.INFO,
                    version + " (" + executable + ")");
        } finally {
            if (process.isAlive()) process.destroyForcibly().waitFor();
        }
    }
}
