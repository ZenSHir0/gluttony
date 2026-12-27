package com.gluttony.license;

import com.gluttony.core.ExtractionException;
import java.util.regex.Pattern;
import static com.gluttony.core.ExtractionException.Reason.TRACK_NOT_ALLOWED;

public final class MediaLicense {
    private static final String LABEL = "(?:cc0(?: 1[.]0)?|cc-zero|public[- ]domain)";
    private static final Pattern FIELD = Pattern.compile(LABEL, Pattern.CASE_INSENSITIVE);
    private static final Pattern DECLARATION = Pattern.compile("(?:license: *)?" + LABEL, Pattern.CASE_INSENSITIVE);

    private MediaLicense() {}

    public static String youtubeFilter(String id) throws ExtractionException {
        if (!id.matches("[A-Za-z0-9_-]{11}")) throw new ExtractionException(ExtractionException.Reason.INVALID_TRACK);
        return "extractor_key=Youtube & id=" + id + " & license~='(?i)^" + LABEL + "$'";
    }

    public static String downloadFilter(String id, String license) throws ExtractionException {
        if (license == null || !FIELD.matcher(license).matches()) throw new ExtractionException(TRACK_NOT_ALLOWED);
        if (!id.matches("[A-Za-z0-9_-]+")) throw new ExtractionException(ExtractionException.Reason.INVALID_TRACK);
        // Check the same item and license again when yt-dlp resolves the download.
        return "id=" + id + " & license=" + license;
    }

    public static void requireForVideo(String caption) throws ExtractionException {
        if (caption == null || caption.lines().map(String::strip).noneMatch(DECLARATION.asMatchPredicate())) {
            throw new ExtractionException(TRACK_NOT_ALLOWED);
        }
    }
}
