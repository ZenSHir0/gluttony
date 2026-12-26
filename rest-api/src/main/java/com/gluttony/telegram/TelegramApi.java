package com.gluttony.telegram;

import com.gluttony.core.Format;
import com.gluttony.processing.AudioTags;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

import java.io.IOException;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.file.Path;
import java.time.Duration;
import java.util.Map;
import java.util.List;
import java.util.ArrayList;
import java.util.UUID;

import static java.net.http.HttpRequest.BodyPublishers.*;

final class TelegramApi implements AutoCloseable {
    private final HttpClient client = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(10)).build();
    private final ObjectMapper json = new ObjectMapper();
    private final URI base;
    private final String ffmpeg;

    TelegramApi(URI base, String ffmpeg) {
        this.ffmpeg = ffmpeg;
        this.base = base;
    }

    JsonNode updates(long offset) throws IOException {
        return request("getUpdates", Map.of("offset", offset, "timeout", 25, "allowed_updates", new String[]{"message"}));
    }

    void text(long chat, String text) throws IOException {
        request("sendMessage", Map.of("chat_id", chat, "text", text));
    }

    void postText(long chat, String text) throws IOException {
        int start = 0;
        while (start < text.length()) {
            int end = Math.min(start + 4000, text.length());
            if (end < text.length() && Character.isHighSurrogate(text.charAt(end - 1))) end--;
            String chunk = text.substring(start, end);
            if (!chunk.isBlank()) {
                request("sendMessage", Map.of("chat_id", chat, "text", chunk,
                        "link_preview_options", Map.of("is_disabled", true)));
            }
            start = end;
        }
    }

    void downloadButton(long chat, String text, String url) throws IOException {
        var button = Map.of("text", "Скачать", "url", url);
        request("sendMessage", Map.of("chat_id", chat, "text", text,
                "reply_markup", Map.of("inline_keyboard", java.util.List.of(java.util.List.of(button)))));
    }

    private JsonNode request(String method, Map<String, ?> data) throws IOException {
        return send(method, "application/json", ofByteArray(json.writeValueAsBytes(data)), 45);
    }

    void upload(long chat, Path file, Format format) throws IOException {
        String field = switch (format) {
            case MP3 -> "audio";
            case MP4 -> "video";
            default -> throw new IOException("Unsupported upload format");
        };
        String boundary = "gluttony-" + UUID.randomUUID();
        String fields = part(boundary, "chat_id", Long.toString(chat));
        if (format == Format.MP3) {
            var tags = AudioTags.read(file.toAbsolutePath().getParent());
            if (!tags.title().isBlank()) fields += part(boundary, "title", tags.title());
            if (!tags.artist().isBlank()) fields += part(boundary, "performer", tags.artist());
        }
        String prefix = fields + "--" + boundary + "\r\nContent-Disposition: form-data; name=\"" + field
                + "\"; filename=\"gluttony." + format.extension() + "\"\r\nContent-Type: " + format.mime + "\r\n\r\n";
        String method = "send" + Character.toUpperCase(field.charAt(0)) + field.substring(1);
        send(method, "multipart/form-data; boundary=" + boundary,
                concat(ofString(prefix), ofFile(file), ofString("\r\n--" + boundary + "--\r\n")), 180);
    }

    void album(long chat, Path archive) throws IOException {
        TelegramAlbum.deliver(archive, ffmpeg, items -> sendBatch(chat, items));
    }

    private void sendBatch(long chat, List<Path> items) throws IOException {
        String boundary = "gluttony-" + UUID.randomUUID();
        var body = new ArrayList<HttpRequest.BodyPublisher>();
        body.add(ofString(part(boundary, "chat_id", Long.toString(chat))));
        var media = new ArrayList<Map<String, String>>();
        boolean group = items.size() > 1;
        String method = "sendMediaGroup";
        for (Path file : items) {
            String ext = file.toString().substring(file.toString().lastIndexOf('.') + 1);
            boolean video = ext.equals("mp4");
            String type = video ? "video" : "photo";
            String mime = video ? "video/mp4" : ext.equals("png") ? "image/png" : "image/jpeg";
            String field = group ? "item" + media.size() : type;
            if (group) media.add(Map.of("type", type, "media", "attach://" + field));
            else method = video ? "sendVideo" : "sendPhoto";
            body.add(ofString("--" + boundary + "\r\nContent-Disposition: form-data; name=\"" + field
                    + "\"; filename=\"" + field + "." + ext + "\"\r\nContent-Type: " + mime + "\r\n\r\n"));
            body.add(ofFile(file));
            body.add(ofString("\r\n"));
        }
        if (group) body.add(1, ofString(part(boundary, "media", json.writeValueAsString(media))));
        body.add(ofString("--" + boundary + "--\r\n"));
        send(method, "multipart/form-data; boundary=" + boundary,
                concat(body.toArray(HttpRequest.BodyPublisher[]::new)), 300);
    }

    private static String part(String boundary, String name, String value) {
        return "--" + boundary + "\r\nContent-Disposition: form-data; name=\"" + name + "\"\r\n\r\n" + value + "\r\n";
    }

    private JsonNode send(String method, String type, HttpRequest.BodyPublisher body, int timeout) throws IOException {
        var request = HttpRequest.newBuilder(base.resolve(method)).timeout(Duration.ofSeconds(timeout))
                .header("Content-Type", type).POST(body).build();
        try {
            var response = client.send(request, HttpResponse.BodyHandlers.ofByteArray());
            if (response.statusCode() != 200) throw new IOException("Telegram HTTP " + response.statusCode());
            JsonNode result = json.readTree(response.body());
            if (!result.path("ok").asBoolean(false)) throw new IOException("Telegram rejected request");
            return result.path("result");
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new IOException("Interrupted");
        }
    }

    public void close() {
        client.shutdownNow();
    }
}
