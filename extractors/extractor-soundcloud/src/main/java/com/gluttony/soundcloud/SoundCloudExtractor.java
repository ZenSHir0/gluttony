package com.gluttony.soundcloud;

import com.gluttony.core.Format;
import com.gluttony.core.ExtractionException;
import com.gluttony.license.MediaLicense;
import java.io.IOException;
import java.nio.file.Path;
import java.util.LinkedHashMap;
import java.util.concurrent.TimeUnit;
import com.gluttony.media.MediaExtractor;
import com.gluttony.media.YtDlpRunner;
import java.net.URI;
import java.util.Locale;

public final class SoundCloudExtractor extends MediaExtractor {
    private record Match(String filter, long created) {}
    private final LinkedHashMap<URI, Match> recent = new LinkedHashMap<>();

    public synchronized void remember(URI url, String id, String license) throws ExtractionException {
        if (!supports(url) || !id.matches("[0-9]+")) throw new ExtractionException(ExtractionException.Reason.INVALID_TRACK);
        String filter = "extractor_key=Soundcloud & " + MediaLicense.downloadFilter(id, license);
        recent.putLast(url, new Match(filter, System.nanoTime()));
        if (recent.size() > 4096) recent.pollFirstEntry();
    }

    @Override
    public Path extract(URI url, Path workDir, Format format) throws IOException, InterruptedException {
        Match match;
        synchronized (this) { match = recent.get(url); }
        if (format != Format.MP3 || match == null || System.nanoTime() - match.created >= TimeUnit.MINUTES.toNanos(15))
            return super.extract(url, workDir, format);
        // Resolve the original permalink and recheck both identity and license before transfer.
        return download(workDir, format, url.toASCIIString(), match.filter, System.nanoTime(), true);
    }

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
