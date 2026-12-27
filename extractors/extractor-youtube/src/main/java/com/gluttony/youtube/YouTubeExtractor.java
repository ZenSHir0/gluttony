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
    protected String videoSelector() {
        var choices = new java.util.ArrayList<String>();
        // '?' allows missing fields in yt-dlp. Require real sizes on BOTH streams first.
        for (String video : java.util.List.of(
                "bestvideo[ext=mp4][vcodec^=avc][width<=1920][height<=1920][fps<=60][vbr<=5000]",
                "bestvideo[ext=mp4][vcodec^=avc]", "bestvideo[ext=mp4]")) {
            for (int audio : new int[]{55, 105, 205, 15}) {
                choices.add(video + "[filesize<=" + (495 - audio) + "M]+bestaudio[ext=m4a][filesize<=" + audio + "M]");
            }
        }
        choices.add("best[ext=mp4][acodec!=none][filesize<=495M]");

        // HLS estimates can be low. Reserve extra headroom and avoid high-frame-rate streams.
        String audio = "+bestaudio[ext=m4a][filesize<=?55M][filesize_approx<=?55M][abr<=?160]";
        String video = "bestvideo[ext=mp4][fps<=?30][filesize<=?350M][filesize_approx<=?350M]";
        choices.add(video + "[height<=720][filesize_approx>0]" + audio);
        choices.add(video + "[height<=480][width<=854][tbr<=?1500]" + audio);
        choices.add("best[ext=mp4][acodec!=none][height<=480][width<=854][fps<=?30]"
                + "[tbr<=?1600][filesize<=?400M][filesize_approx<=?400M]");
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
