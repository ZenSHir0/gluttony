package com.gluttony.twitter;

import com.gluttony.media.MediaExtractor;
import com.gluttony.media.CdnSource;
import com.gluttony.media.YtDlpRunner;
import com.gluttony.core.Format;
import com.gluttony.core.ExtractionException;
import java.io.IOException;
import java.net.URLEncoder;
import java.net.http.*;
import java.nio.charset.StandardCharsets;
import java.nio.file.*;
import java.time.Duration;
import java.net.URI;
import java.util.Locale;

public final class TwitterExtractor extends MediaExtractor implements CdnSource {
    private final Posts posts;
    private final TwitterArchive archive;

    public TwitterExtractor(YtDlpRunner runner, String ffmpeg, Posts posts, TwitterArchive archive) {
        super(runner, ffmpeg, "Twitter", "[0-9]+");
        this.posts = posts;
        this.archive = archive;
    }

    @Override
    public Format defaultFormat() { return null; }

    @Override
    public boolean accepts(Format format) {
        return format == Format.JSON || format == Format.MP4 || format == Format.ZIP;
    }

    @Override
    public boolean supports(URI url) {
        return url.getHost().toLowerCase(Locale.ROOT).matches("((www|mobile)[.])?(x|twitter)[.]com")
                && url.getRawPath().matches("/([A-Za-z0-9_]+|i/web)/status/[0-9]+(/(video|photo)/[0-9]+)?/?");
    }

    public Media resolveMedia(URI url, Format format) throws IOException {
        if (!supports(url) || format != null && format != Format.MP4) throw new IllegalArgumentException();
        return archive.resolveMedia(url.getRawPath().split("/status/")[1].split("/")[0], format == Format.MP4);
    }

    @Override
    public Result fetch(URI url, Path dir, Format format) throws IOException, InterruptedException {
        if (!supports(url)) throw new IllegalArgumentException("Invalid post");
        if (format == null || format == Format.MP4) {
            String id = url.getRawPath().split("/status/")[1].split("/")[0];
            try {
                return archive.post(id, dir, format == Format.MP4);
            } catch (ExtractionException e) {
                if (format != Format.MP4 || e.reason() != ExtractionException.Reason.LOOKUP_FAILED) throw e;
                return new Result(super.extract(url, dir, format), format);
            }
        }
        if (!accepts(format)) throw new IllegalArgumentException("Invalid format");
        return new Result(export(url, dir, format), format);
    }

    @Override
    public Path extract(URI url, Path dir, Format format) throws IOException, InterruptedException {
        return fetch(url, dir, format).file();
    }

    private Path export(URI url, Path dir, Format format) throws IOException, InterruptedException {
        if (format == Format.ZIP) {
            String id = url.getRawPath().split("/status/")[1].split("/")[0];
            return archive.download(id, dir);
        }
        String path = url.getRawPath().replaceFirst("/(photo|video)/[0-9]+/?$", "");
        URI endpoint = URI.create("https://publish.x.com/oembed?omit_script=true&url=" +
                URLEncoder.encode("https://twitter.com" + path, StandardCharsets.UTF_8));
        Path file = dir.resolve("post.json");
        posts.fetch(endpoint, file);
        return file;
    }

    @FunctionalInterface
    public interface Posts {
        void fetch(URI endpoint, Path file) throws IOException, InterruptedException;

        static Posts publicPosts() {
            HttpClient client = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(10)).build();
            return (endpoint, file) -> {
                var request = HttpRequest.newBuilder(endpoint).timeout(Duration.ofSeconds(20)).GET().build();
                var response = client.send(request, HttpResponse.BodyHandlers.ofString());
                if (response.statusCode() != 200 || !response.body().stripLeading().startsWith("{")
                        || !response.body().contains("\"html\"")) {
                    throw new ExtractionException(ExtractionException.Reason.LOOKUP_FAILED);
                }
                Files.writeString(file, response.body());
            };
        }
    }
}
