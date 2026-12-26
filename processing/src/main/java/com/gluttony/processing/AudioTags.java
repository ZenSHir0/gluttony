package com.gluttony.processing;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;

public record AudioTags(String title, String artist) {
    public static AudioTags read(Path directory) throws IOException {
        return new AudioTags(readTag(directory.resolve("title.txt")), readTag(directory.resolve("artist.txt")));
    }

    private static String readTag(Path file) throws IOException {
        if (!Files.isRegularFile(file) || Files.size(file) > 4096) return "";
        String text = Files.readString(file).replaceAll("\\p{Cntrl}", " ").strip();
        return text.codePointCount(0, text.length()) > 256 ? text.substring(0, text.offsetByCodePoints(0, 256)) : text;
    }
}
