package com.gluttony.storage;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Comparator;
import java.util.UUID;

public final class TempStorage implements AutoCloseable {
    private final Path root = Files.createTempDirectory("gluttony-");

    public TempStorage() throws IOException {}

    public Path create(UUID id) throws IOException {
        return Files.createDirectory(root.resolve(id.toString()));
    }

    public void delete(UUID id) throws IOException {
        Path directory = root.resolve(id.toString());
        if (Files.notExists(directory)) return;
        try (var files = Files.walk(directory)) {
            for (Path path : files.sorted(Comparator.reverseOrder()).toList()) {
                Files.deleteIfExists(path);
            }
        }
    }

    public void close() throws IOException {
        try (var dirs = Files.list(root)) {
            for (Path dir : dirs.toList()) delete(UUID.fromString(dir.getFileName().toString()));
        }
        Files.delete(root);
    }
}
