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
        return downloadMedia(url, workDir, format, false).file();
    }

    protected Result downloadMedia(URI url, Path workDir, Format format, boolean allowSilent)
            throws IOException, InterruptedException {
        if (!supports(url) || !accepts(format)) throw new IllegalArgumentException("Invalid media request");
        Path metadata = workDir.resolve("track.txt");
        runner.run(workDir, List.of("--skip-download", "--simulate", "--print",
                "%(extractor_key)s:%(id)s:%(license)s", "--", url.toASCIIString()), LOOKUP_FAILED);
        if (Files.size(metadata) > 256) throw new ExtractionException(INVALID_TRACK);
        var track = trackPattern.matcher(Files.readString(metadata).strip());
        if (!track.matches()) throw new ExtractionException(INVALID_TRACK);
        String id = track.group(1);
        String license = track.group(2);
        boolean licensed = false;
                // List.of("cc0", "cc0 1.0", "cc-zero", "public-domain", "public domain")
                // .contains(license.toLowerCase(Locale.ROOT));
        boolean video = format == Format.MP4;
        if (!licensed && !(video && allowSilent)) throw new ExtractionException(TRACK_NOT_ALLOWED);
        Path source = workDir.resolve(video ? "video.mp4" : "source.audio");
        String selector = video ? "best[ext=mp4]/bestvideo[ext=mp4]+bestaudio[ext=m4a]/bestvideo[ext=mp4]" : "bestaudio/best";
        if (!licensed) selector = "bestvideo[ext=mp4][acodec=none]";
        String filter = "id=" + id + (licensed ? " & license=" + license : "");
        var failure = licensed ? DOWNLOAD_FAILED : VIDEO_ONLY_UNAVAILABLE;
        runner.run(workDir, List.of("--ffmpeg-location", ffmpeg, "--format", selector,
                "--merge-output-format", "mp4",
                "--match-filter", filter, "--max-filesize", video ? "500M" : "200M",
                "--no-overwrites", "--fixup", "never", "--output", source.getFileName().toString(),
                "--", downloadUrl(url, id)), failure);
        if (!Files.isRegularFile(source) || Files.size(source) == 0) throw new ExtractionException(failure);
        return new Result(source, format, licensed ? null : "Видео без звука. Для аудиодорожки нет отметки CC0 или Public Domain.");
    }
}
