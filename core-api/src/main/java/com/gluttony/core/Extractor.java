package com.gluttony.core;

import java.io.IOException;
import java.net.URI;
import java.nio.file.Path;

public interface Extractor {
    boolean supports(URI url);

    Format defaultFormat();

    /** A short link may not reveal its format until the worker opens it. */
    default Format defaultFormat(URI url) { return defaultFormat(); }

    default boolean accepts(URI url, Format format) { return accepts(format); }

    record Post(String id, String name, String handle, String text, java.util.List<Result> parents, boolean partial) {
        public Post(String id, String name, String handle, String text) {
            this(id, name, handle, text, java.util.List.of(), false);
        }
        public Post { parents = java.util.List.copyOf(parents); }
    }

    record Result(Path file, Format format, Post post) {
        public Result(Path file, Format format) { this(file, format, null); }
    }

    default Result fetch(URI url, Path dir, Format format) throws IOException, InterruptedException {
        return new Result(extract(url, dir, format), format);
    }

    default boolean accepts(Format format) {
        return format == defaultFormat();
    }

    /** MP3 jobs return source audio for encoding. Other jobs return the finished file. */
    Path extract(URI url, Path workDir, Format format) throws IOException, InterruptedException;
}
