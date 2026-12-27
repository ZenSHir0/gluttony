package com.gluttony.youtube;

import com.gluttony.media.MediaExtractor;
import com.gluttony.media.YtDlpRunner;
import com.gluttony.core.Format;
import java.net.URI;
import java.util.Locale;

public final class YouTubeExtractor extends MediaExtractor {
    public YouTubeExtractor(YtDlpRunner runner, String ffmpeg) {
        super(runner, ffmpeg, "Youtube", "[A-Za-z0-9_-]{11}");
    }

    @Override
    protected String requestedId(URI url) {
        String path = url.getRawPath();
        if (path.equals("/watch")) {
            return java.util.Arrays.stream(url.getRawQuery().split("&"))
                    .filter(part -> part.matches("v=[A-Za-z0-9_-]{11}"))
                    .findFirst().orElseThrow().substring(2);
        }
        return path.substring(path.lastIndexOf('/') + 1);
    }

    @Override
    public boolean accepts(Format format) { return format == Format.MP3 || format == Format.MP4; }

    @Override
    public boolean supports(URI url) {
        String path = url.getRawPath();
        return switch (url.getHost().toLowerCase(Locale.ROOT)) {
            case "youtu.be" -> path.matches("/[A-Za-z0-9_-]{11}/?");
            case "youtube.com", "www.youtube.com", "m.youtube.com", "music.youtube.com" ->
                    path.matches("/(shorts|embed|live)/[A-Za-z0-9_-]{11}/?") ||
                    (path.equals("/watch") && url.getRawQuery() != null &&
                    java.util.Arrays.stream(url.getRawQuery().split("&"))
                            .anyMatch(part -> part.matches("v=[A-Za-z0-9_-]{11}")));
            default -> false;
        };
    }
}
