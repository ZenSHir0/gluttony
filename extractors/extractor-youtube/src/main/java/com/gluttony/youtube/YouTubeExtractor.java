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

    private static String sizeLimit(int mib) {
        // Some streams only report an estimate. Keep streams with no size under the runtime cap.
        return "[filesize<=?" + mib + "M][filesize_approx<=?" + mib + "M]";
    }

    @Override
    protected String videoSelector() {
        // Filter before yt-dlp ranks formats. Leave 5 MiB for MP4 muxing overhead.
        var choices = new java.util.ArrayList<String>();
        for (String video : java.util.List.of(
                "bestvideo[ext=mp4][vcodec^=avc][width<=1920][height<=1920][fps<=60][vbr<=5000]",
                "bestvideo[ext=mp4][vcodec^=avc]", "bestvideo[ext=mp4]")) {
            for (int audio : new int[]{55, 105, 205, 15}) {
                choices.add(video + sizeLimit(495 - audio) + "+bestaudio[ext=m4a]" + sizeLimit(audio));
            }
        }
        choices.add("best[ext=mp4][acodec!=none]" + sizeLimit(495));
        return String.join("/", choices);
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
