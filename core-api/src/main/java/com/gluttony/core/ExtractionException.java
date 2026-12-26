package com.gluttony.core;

import java.io.IOException;

public final class ExtractionException extends IOException {
    public enum Reason {
        LOOKUP_FAILED, INVALID_TRACK, TRACK_NOT_ALLOWED, DOWNLOAD_FAILED, TIMEOUT, NO_MEDIA, TOO_LARGE, REGION_BLOCKED,
        VIDEO_ONLY_UNAVAILABLE
    }

    private final Reason reason;

    public ExtractionException(Reason reason) {
        this(reason, null);
    }

    public ExtractionException(Reason reason, Throwable cause) {
        super(reason.name(), cause);
        this.reason = reason;
    }

    public Reason reason() {
        return reason;
    }
}
