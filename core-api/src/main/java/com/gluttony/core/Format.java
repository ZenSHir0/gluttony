package com.gluttony.core;

public enum Format {
    MP3("audio/mpeg"), MP4("video/mp4"), JSON("application/json"), ZIP("application/zip"), TXT("text/plain");

    public final String mime;

    Format(String mime) {
        this.mime = mime;
    }

    public String extension() {
        return name().toLowerCase(java.util.Locale.ROOT);
    }
}
