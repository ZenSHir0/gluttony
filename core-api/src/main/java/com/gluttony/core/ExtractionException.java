package com.gluttony.core;

import java.io.IOException;

public final class ExtractionException extends IOException {
    public enum Reason {
        LOOKUP_FAILED, INVALID_TRACK, TRACK_NOT_ALLOWED, DOWNLOAD_FAILED, TIMEOUT, NO_MEDIA, TOO_LARGE, REGION_BLOCKED,
        LOW_DISK, AUDIO_MISSING
    }

    private final Reason reason;
    private final String diagnostic;

    public ExtractionException(Reason reason) {
        this(reason, null);
    }

    public ExtractionException(Reason reason, Throwable cause) {
        this(reason, cause, "");
    }

    public ExtractionException(Reason reason, Throwable cause, String diagnostic) {
        super(reason.name(), cause);
        this.diagnostic = diagnostic;
        this.reason = reason;
    }

    public String diagnostic() {
        return diagnostic;
    }

    public Reason reason() {
        return reason;
    }
}
