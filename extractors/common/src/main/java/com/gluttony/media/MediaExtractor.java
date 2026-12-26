package com.gluttony.media;

import com.gluttony.core.Format;
import com.gluttony.core.Extractor;
import com.gluttony.core.ExtractionException;
import static com.gluttony.core.ExtractionException.Reason.*;

import java.io.IOException;
import java.net.URI;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Locale;
import java.util.List;
import java.util.regex.Pattern;

public abstract class MediaExtractor implements Extractor {
    private final YtDlpRunner runner;
    private final String ffmpeg;
    private final Pattern trackPattern;

    protected MediaExtractor(YtDlpRunner runner, String ffmpeg, String key, String idPattern) {
        this.runner = runner;
        this.ffmpeg = ffmpeg;
        this.trackPattern = Pattern.compile("(?i)" + Pattern.quote(key) + ":(" + idPattern + "):([^\\r\\n]*)");
    }

    protected String downloadUrl(URI url, String id) {
        return url.toASCIIString();
    }

    @Override
    public Format defaultFormat() { return Format.MP4; }

    @Override
    public Path extract(URI url, Path workDir, Format format) throws IOException, InterruptedException {
        if (!supports(url) || !accepts(format)) throw new IllegalArgumentException("Invalid media request");
        Path metadata = workDir.resolve("track.txt");
        runner.run(workDir, List.of("--skip-download", "--simulate", "--print",
                "%(extractor_key)s:%(id)s:%(license)s", "--", url.toASCIIString()), LOOKUP_FAILED);
        if (Files.size(metadata) > 256) throw new ExtractionException(INVALID_TRACK);
        var track = trackPattern.matcher(Files.readString(metadata).strip());
        if (!track.matches()) throw new ExtractionException(INVALID_TRACK);
        String id = track.group(1);
        String license = track.group(2);
        if (!List.of("cc0", "cc0 1.0", "cc-zero", "public-domain", "public domain")
                .contains(license.toLowerCase(Locale.ROOT))) {
            throw new ExtractionException(TRACK_NOT_ALLOWED);
        }
        boolean video = format == Format.MP4;
        Path source = workDir.resolve(video ? "video.mp4" : "source.audio");
        String selector = video ? "best[ext=mp4]/bestvideo[ext=mp4]+bestaudio[ext=m4a]/bestvideo[ext=mp4]" : "bestaudio/best";
        runner.run(workDir, List.of("--ffmpeg-location", ffmpeg, "--format", selector,
                "--merge-output-format", "mp4",
                "--match-filter", "id=" + id + " & license=" + license, "--max-filesize", video ? "500M" : "200M",
                "--no-overwrites", "--fixup", "never", "--output", source.getFileName().toString(),
                "--", downloadUrl(url, id)), DOWNLOAD_FAILED);
        if (!Files.isRegularFile(source) || Files.size(source) == 0) throw new ExtractionException(DOWNLOAD_FAILED);
        return source;
    }
}
