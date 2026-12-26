package com.gluttony.telegram;

import com.gluttony.core.Format;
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
import java.util.UUID;

import static java.net.http.HttpRequest.BodyPublishers.*;

final class TelegramApi implements AutoCloseable {
    private final HttpClient client = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(10)).build();
    private final ObjectMapper json = new ObjectMapper();
    private final URI base;

    TelegramApi(URI base) {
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
            default -> "document";
        };
        String boundary = "gluttony-" + UUID.randomUUID();
        String prefix = "--" + boundary + "\r\nContent-Disposition: form-data; name=\"chat_id\"\r\n\r\n"
                + chat + "\r\n--" + boundary + "\r\nContent-Disposition: form-data; name=\"" + field
                + "\"; filename=\"gluttony." + format.extension() + "\"\r\nContent-Type: " + format.mime + "\r\n\r\n";
        String method = "send" + Character.toUpperCase(field.charAt(0)) + field.substring(1);
        send(method, "multipart/form-data; boundary=" + boundary,
                concat(ofString(prefix), ofFile(file), ofString("\r\n--" + boundary + "--\r\n")), 180);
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
