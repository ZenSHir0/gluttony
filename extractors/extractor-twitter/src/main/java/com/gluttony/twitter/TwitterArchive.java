package com.gluttony.twitter;

import com.gluttony.core.ExtractionException;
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

    private List<Attachment> attachments(String id) throws IOException {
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
        JsonNode media = tweet.path("media");
        List<JsonNode> items = new ArrayList<>();
        if (media.path("all").isArray() && !media.path("all").isEmpty()) {
            media.path("all").forEach(items::add);
        } else {
            media.path("photos").forEach(items::add);
            media.path("videos").forEach(items::add);
        }
        if (items.isEmpty()) throw new ExtractionException(NO_MEDIA);
        if (items.size() > 16) throw new ExtractionException(TOO_LARGE);
        List<Attachment> result = new ArrayList<>();
        for (var item : items) result.add(parse(item));
        if (result.stream().anyMatch(item -> !item.photo()) && tweet.path("text").asString("").lines()
                .map(String::strip).noneMatch(line -> line.matches("(?i)(license: *)?(cc0( 1[.]0)?|public domain)"))) {
            throw new ExtractionException(TRACK_NOT_ALLOWED);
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
        return new MediaFiles(transport).download(attachments(id), dir, false);
    }
}
