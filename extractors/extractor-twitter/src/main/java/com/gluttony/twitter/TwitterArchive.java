package com.gluttony.twitter;

import com.gluttony.core.ExtractionException;
import com.gluttony.core.Extractor.Result;
import com.gluttony.core.Extractor.Post;
import com.gluttony.core.Format;
import com.gluttony.license.MediaLicense;
import java.nio.file.Files;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

import java.io.*;
import java.net.*;
import java.nio.file.Path;
import java.util.*;
import com.gluttony.media.MediaFiles;
import com.gluttony.media.MediaFiles.Attachment;

import static com.gluttony.core.ExtractionException.Reason.*;

public record TwitterArchive(Transport transport) {
    private static final ObjectMapper JSON = new ObjectMapper();
    private static final int METADATA_LIMIT = 1024 * 1024;

    @FunctionalInterface
    public interface Transport extends MediaFiles.Transport {}

    public static Transport http() {
        return MediaFiles.http()::open;
    }

    private JsonNode lookup(String id) throws IOException {
        JsonNode tweet;
        try (var stream = transport.open(URI.create("https://api.fxtwitter.com/status/" + id))) {
            byte[] data = stream.readNBytes(METADATA_LIMIT + 1);
            if (data.length > METADATA_LIMIT) throw new ExtractionException(TOO_LARGE);
            tweet = JSON.readTree(data).path("tweet");
        } catch (ExtractionException e) {
            throw e;
        } catch (IOException | RuntimeException e) {
            throw new ExtractionException(e instanceof SocketTimeoutException ? TIMEOUT : LOOKUP_FAILED, e);
        }
        if (!id.equals(tweet.path("id").asString(""))) throw new ExtractionException(LOOKUP_FAILED);
        return tweet;
    }

    private List<Attachment> attachments(JsonNode tweet, boolean automatic) throws IOException {
        JsonNode media = tweet.path("media");
        List<JsonNode> items = new ArrayList<>();
        if (media.path("all").isArray() && !media.path("all").isEmpty()) {
            media.path("all").forEach(items::add);
        } else {
            media.path("photos").forEach(items::add);
            media.path("videos").forEach(items::add);
        }
        if (items.isEmpty() && !automatic) throw new ExtractionException(NO_MEDIA);
        if (items.size() > 16) throw new ExtractionException(TOO_LARGE);
        List<Attachment> result = new ArrayList<>();
        for (var item : items) {
            Attachment file = parse(item);
            boolean gif = item.path("type").asString("").equals("gif")
                    || file.url().getPath().startsWith("/tweet_video/");
            if (!file.photo() && !gif) MediaLicense.requireForVideo(tweet.path("text").asString(""));
            result.add(file);
        }
        return result;
    }

    private static Attachment parse(JsonNode item) throws ExtractionException {
        boolean photo = switch (item.path("type").asString("")) {
            case "photo" -> true;
            case "video", "gif" -> false;
            default -> throw new ExtractionException(LOOKUP_FAILED);
        };
        URI uri;
        try {
            uri = URI.create(item.path("url").asString(""));
        } catch (IllegalArgumentException e) {
            throw new ExtractionException(LOOKUP_FAILED);
        }
        String host = photo ? "pbs.twimg.com" : "video.twimg.com";
        if (!"https".equals(uri.getScheme()) || !host.equalsIgnoreCase(uri.getHost())
                || uri.getRawUserInfo() != null || uri.getPort() != -1) {
            throw new ExtractionException(LOOKUP_FAILED);
        }
        return new Attachment(uri, photo);
    }

    public Path download(String id, Path dir) throws IOException, InterruptedException {
        return new MediaFiles(transport).download(attachments(lookup(id), false), dir, false);
    }

    Result post(String id, Path dir, boolean videoOnly) throws IOException, InterruptedException {
        JsonNode tweet = lookup(id);
        String text = tweet.path("text").asString("").strip();
        String author = tweet.path("author").path("screen_name").asString("");
        String name = tweet.path("author").path("name").asString("").strip();
        try {
            List<Attachment> items = attachments(tweet, true);
            if (videoOnly) items = items.stream().filter(a -> !a.photo()).limit(1).toList();
            if (!items.isEmpty()) {
                boolean singleVideo = items.size() == 1 && !items.getFirst().photo();
                Path file = new MediaFiles(transport).download(items, dir, singleVideo);
                return new Result(file, singleVideo ? Format.MP4 : Format.ZIP, new Post(id, name, author, videoOnly ? "" : text));
            }
        } catch (ExtractionException e) {
            if (videoOnly || text.isBlank()) throw e;
            text += e.reason() == TRACK_NOT_ALLOWED ? "\n\nВидео без отметки CC0 или Public Domain."
                    : "\n\nВложения не удалось загрузить.";
        }
        if (videoOnly || text.isBlank()) throw new ExtractionException(NO_MEDIA);
        String plain = author.isBlank() ? text : "@" + author + "\n" + text;
        return new Result(Files.writeString(dir.resolve("post.txt"), plain), Format.TXT,
                new Post(id, name, author, text));
    }
}
