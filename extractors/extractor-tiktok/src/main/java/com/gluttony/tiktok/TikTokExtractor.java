package com.gluttony.tiktok;

import com.gluttony.media.MediaExtractor;
import com.gluttony.media.YtDlpRunner;
import com.gluttony.media.MediaFiles.Attachment;
import com.gluttony.core.Format;
import com.gluttony.core.ExtractionException;
import java.io.IOException;
import java.nio.file.Path;
import java.net.URI;
import java.util.Locale;
import java.util.List;
import java.util.regex.Pattern;
import static com.gluttony.core.ExtractionException.Reason.*;

public final class TikTokExtractor extends MediaExtractor {
    private static final Pattern POST = Pattern.compile("/@[A-Za-z0-9._-]+/(photo|video)/([0-9]{1,22})/?");
    private final TikTokPhotos photos;

    public TikTokExtractor(YtDlpRunner runner, String ffmpeg, TikTokPhotos photos) {
        super(runner, ffmpeg, "TikTok", "[0-9]+");
        this.photos = photos;
    }

    @Override
    public boolean supports(URI url) {
        if (!"https".equalsIgnoreCase(url.getScheme()) || url.getHost() == null
                || url.getRawUserInfo() != null || url.getPort() != -1) return false;
        return switch (url.getHost().toLowerCase(Locale.ROOT)) {
            case "vm.tiktok.com", "vt.tiktok.com" -> url.getRawPath().matches("/[A-Za-z0-9_-]+/?");
            case "www.tiktok.com", "tiktok.com", "m.tiktok.com" ->
                    POST.matcher(url.getRawPath()).matches() || url.getRawPath().matches("/t/[A-Za-z0-9_-]+/?");
            default -> false;
        };
    }

    @Override
    public Format defaultFormat(URI url) {
        var match = POST.matcher(url.getRawPath());
        if (!match.matches()) return null;
        return match.group(1).equals("photo") ? Format.ZIP : Format.MP4;
    }

    @Override
    public boolean accepts(URI url, Format format) {
        return format == Format.ZIP || (format == Format.MP4 && defaultFormat(url) != Format.ZIP);
    }

    @Override
    public Path extract(URI url, Path dir, Format format) throws IOException, InterruptedException {
        return fetch(url, dir, format).file();
    }

    @Override
    public Result fetch(URI url, Path dir, Format format) throws IOException, InterruptedException {
        if (!supports(url) || (format != null && !accepts(url, format))) throw new IllegalArgumentException();
        boolean shortLink = defaultFormat(url) == null;
        if (shortLink && format == Format.MP4) return new Result(super.extract(url, dir, format), format);
        for (int hop = 0; defaultFormat(url) == null; hop++) {
            if (hop >= 4) throw new ExtractionException(LOOKUP_FAILED);
            url = photos.expand(url);
            if (!supports(url)) throw new ExtractionException(LOOKUP_FAILED);
        }
        var match = POST.matcher(url.getRawPath());
        if (!match.matches()) throw new ExtractionException(LOOKUP_FAILED);
        if (format == Format.ZIP || defaultFormat(url) == Format.ZIP || shortLink) {
            List<Attachment> images;
            try {
                images = photos.lookup(url, match.group(2));
            } catch (ExtractionException e) {
                if (format != null || defaultFormat(url) != Format.MP4 || e.reason() != LOOKUP_FAILED) throw e;
                images = List.of();
            }
            if (!images.isEmpty()) return new Result(photos.archive(images, dir), Format.ZIP);
            if (format == Format.ZIP || defaultFormat(url) == Format.ZIP) throw new ExtractionException(NO_MEDIA);
        }
        return new Result(super.extract(url, dir, Format.MP4), Format.MP4);
    }
}
