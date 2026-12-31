package com.gluttony.media;

import com.gluttony.core.Format;
import com.gluttony.core.Extractor;
import com.gluttony.core.ExtractionException;
import static com.gluttony.core.ExtractionException.Reason.*;

import java.io.IOException;
import java.net.URI;
import java.nio.file.Files;
import java.nio.file.Path;
import com.gluttony.license.MediaLicense;
import java.util.concurrent.TimeUnit;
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

    protected String requestedId(URI url) { return null; }

    protected List<String> artworkOptions() { return List.of(); }

    protected String downloadUrl(URI url, String id) {
        return url.toASCIIString();
    }

    @Override
    public Format defaultFormat() { return Format.MP4; }

    @Override
    public Path extract(URI url, Path workDir, Format format) throws IOException, InterruptedException {
        if (!supports(url) || !accepts(format)) throw new IllegalArgumentException("Invalid media request");
        long started = System.nanoTime();
        String requested = requestedId(url);
        if (requested != null) {
            return download(workDir, format, url.toASCIIString(), MediaLicense.youtubeFilter(requested), started, true);
        }
        Path metadata = workDir.resolve("track.txt");
        runner.run(workDir, List.of("--skip-download", "--simulate", "--print",
                "%(extractor_key)s:%(id)s:%(license)s",
                "--print-to-file", "%(track,title|)s", "title.txt",
                "--print-to-file", "%(artist,uploader|)s", "artist.txt",
                "--", url.toASCIIString()), LOOKUP_FAILED);
        if (Files.size(metadata) > 256) throw new ExtractionException(INVALID_TRACK);
        var track = trackPattern.matcher(Files.readString(metadata).strip());
        if (!track.matches()) throw new ExtractionException(INVALID_TRACK);
        String id = track.group(1);
        String license = track.group(2);
        String filter = MediaLicense.downloadFilter(id, license);
        return download(workDir, format, downloadUrl(url, id), filter, started, false);
    }

    protected String videoSelector() {
        return "bestvideo[ext=mp4][vcodec^=avc][width<=1920][height<=1920][fps<=60][vbr<=5000]+bestaudio[ext=m4a]/"
                + "bestvideo[ext=mp4][vcodec^=avc]+bestaudio[ext=m4a]/best[ext=mp4][acodec!=none]/bestvideo[ext=mp4]+bestaudio[ext=m4a]";
    }

    protected final Path download(Path workDir, Format format, String url, String filter, long started, boolean singlePass)
            throws IOException, InterruptedException {
        boolean video = format == Format.MP4;
        Path source = workDir.resolve(video ? "video.mp4" : "source.audio");
        String selector = video ? videoSelector() : "bestaudio/best";
        var options = new java.util.ArrayList<>(List.of("--ffmpeg-location", ffmpeg, "--format", selector,
                "--merge-output-format", "mp4",
                "--match-filter", filter, "--max-filesize", video ? "500M" : "200M",
                "--no-overwrites", "--fixup", "never", "--output", source.getFileName().toString()));
        options.addAll(artworkOptions());
        if (singlePass) {
            if (video) {
                options.addAll(List.of("--check-formats",
                        "--print-to-file", "pre_process:%(id)s", "resolved.txt",
                        "--print-to-file", "before_dl:%(height)s %(fps)s %(filesize_approx)s", "estimate.txt",
                        "--print-to-file", "before_dl:%(format_id)s", "selected.txt"));
            }
            options.addAll(List.of("--no-simulate", "--print-to-file", "before_dl:%(id)s", "matched.txt",
                    "--print-to-file", "before_dl:%(track,title|)s", "title.txt",
                    "--print-to-file", "before_dl:%(artist,uploader|)s", "artist.txt"));
        }
        options.addAll(List.of("--", url));
        long downloading = System.nanoTime();
        runner.run(workDir, options, DOWNLOAD_FAILED);
        long downloaded = System.nanoTime();
        System.getLogger(MediaExtractor.class.getName()).log(System.Logger.Level.INFO,
                "timing job=" + workDir.getFileName() + (singlePass
                ? " singlePassMs=" + (downloaded - started) / 1_000_000
                : " lookupMs=" + (downloading - started) / 1_000_000
                    + " downloadMergeMs=" + (downloaded - downloading) / 1_000_000));
        // A filtered-out item exits successfully without reaching before_dl.
        if (singlePass && !Files.exists(source) && !Files.exists(workDir.resolve("matched.txt")))
            throw new ExtractionException(TRACK_NOT_ALLOWED);
        if (!Files.isRegularFile(source) || Files.size(source) == 0) throw new ExtractionException(DOWNLOAD_FAILED);
        if (singlePass && video && Files.size(source) > 500L * 1024 * 1024)
            throw new ExtractionException(TOO_LARGE, null, "stage=merged bytes=" + Files.size(source));
        if (video) verifyStreams(source);
        return source;
    }

    private void verifyStreams(Path source) throws IOException, InterruptedException {
        Process check = new ProcessBuilder(ffmpeg, "-nostdin", "-v", "error", "-xerror",
                "-abort_on", "empty_output_stream", "-protocol_whitelist", "file",
                "-i", source.toAbsolutePath().toString(), "-map", "0:v:0", "-map", "0:a:0",
                "-t", "2", "-c:v", "copy", "-c:a", "pcm_s16le", "-f", "null", "-")
                .redirectOutput(ProcessBuilder.Redirect.DISCARD)
                .redirectError(ProcessBuilder.Redirect.DISCARD).start();
        try {
            if (!check.waitFor(30, TimeUnit.SECONDS)) throw new ExtractionException(TIMEOUT);
            if (check.exitValue() != 0) throw new ExtractionException(AUDIO_MISSING);
        } finally {
            if (check.isAlive()) check.destroyForcibly().waitFor();
        }
    }
}
