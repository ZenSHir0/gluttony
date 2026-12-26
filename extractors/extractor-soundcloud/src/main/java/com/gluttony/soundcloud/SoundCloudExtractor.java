package com.gluttony.soundcloud;

import com.gluttony.core.Format;
import com.gluttony.media.MediaExtractor;
import com.gluttony.media.YtDlpRunner;
import java.net.URI;
import java.util.Locale;

public final class SoundCloudExtractor extends MediaExtractor {
    public SoundCloudExtractor(YtDlpRunner runner, String ffmpeg) {
        super(runner, ffmpeg, "Soundcloud", "[0-9]+");
    }

    @Override
    public Format defaultFormat() { return Format.MP3; }

    @Override
    protected java.util.List<String> artworkOptions() {
        return java.util.List.of("--write-thumbnail", "-o", "thumbnail:artwork.%(ext)s");
    }

    @Override
    protected String downloadUrl(URI url, String id) {
        return "https://api.soundcloud.com/tracks/" + id;
    }

    @Override
    public boolean supports(URI url) {
        if (url.getHost() == null || !"https".equalsIgnoreCase(url.getScheme())
                || url.getPort() != -1 || url.getRawUserInfo() != null) return false;
        return switch (url.getHost().toLowerCase(Locale.ROOT)) {
            case "on.soundcloud.com" -> url.getRawPath().matches("/[A-Za-z0-9_-]+/?");
            case "soundcloud.com", "www.soundcloud.com", "m.soundcloud.com" ->
                    url.getRawPath().matches("/[A-Za-z0-9_-]+/[A-Za-z0-9_-]+/?");
            default -> false;
        };
    }
}
