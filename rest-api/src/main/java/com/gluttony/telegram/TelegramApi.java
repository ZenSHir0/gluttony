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

    void loginQr(long chat, String url) throws IOException {
        com.google.zxing.common.BitMatrix matrix;
        try {
            matrix = new com.google.zxing.qrcode.QRCodeWriter().encode(url,
                    com.google.zxing.BarcodeFormat.QR_CODE, 640, 640);
        } catch (com.google.zxing.WriterException e) {
            throw new IOException("QR generation failed");
        }
        var image = new java.awt.image.BufferedImage(640, 640, java.awt.image.BufferedImage.TYPE_BYTE_BINARY);
        for (int y = 0; y < 640; y++) for (int x = 0; x < 640; x++)
            image.setRGB(x, y, matrix.get(x, y) ? 0 : 0xffffff);
        var png = new java.io.ByteArrayOutputStream();
        javax.imageio.ImageIO.write(image, "png", png);
        String boundary = "vk-" + UUID.randomUUID();
        var button = Map.of("text", "Войти через VK ID", "url", url);
        String fields = part(boundary, "chat_id", Long.toString(chat))
                + part(boundary, "protect_content", "true")
                + part(boundary, "caption", "Сканируй камерой телефона или нажми кнопку. Вход только на id.vk.com. "
                        + "Через 5 минут QR устареет. После входа отправь сюда команду со страницы подтверждения.")
                + part(boundary, "reply_markup", json.writeValueAsString(Map.of("inline_keyboard", List.of(List.of(button)))))
                + "--" + boundary + "\r\nContent-Disposition: form-data; name=\"photo\"; filename=\"vk.png\"\r\nContent-Type: image/png\r\n\r\n";
        send("sendPhoto", "multipart/form-data; boundary=" + boundary, concat(ofString(fields),
                ofByteArray(png.toByteArray()), ofString("\r\n--" + boundary + "--\r\n")), 30);
    }

    void postCards(long chat, List<String> cards) throws IOException {
        for (String card : cards) {
            request("sendMessage", Map.of("chat_id", chat, "text", card, "parse_mode", "HTML",
                    "link_preview_options", Map.of("is_disabled", true)));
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

    void upload(long chat, Path file, Format format, String caption) throws IOException {
        if (format != Format.MP4) {
            sendFile(chat, file, format, caption);
            return;
        }
        Path prepared = TelegramVideo.prepare(ffmpeg, file);
        try {
            sendFile(chat, prepared, format, caption);
        } finally {
            java.nio.file.Files.deleteIfExists(prepared);
        }
    }

    private void sendFile(long chat, Path file, Format format, String caption) throws IOException {
        String field = switch (format) {
            case MP3 -> "audio";
            case MP4 -> "video";
            default -> throw new IOException("Unsupported upload format");
        };
        String boundary = "gluttony-" + UUID.randomUUID();
        String fields = part(boundary, "chat_id", Long.toString(chat));
        if (format == Format.MP4) fields += part(boundary, "supports_streaming", "true");
        if (caption != null) fields += captionFields(boundary, caption);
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

    private static String captionFields(String boundary, String caption) {
        return part(boundary, "caption", caption) + part(boundary, "parse_mode", "HTML");
    }

    void album(long chat, Path archive, String caption) throws IOException {
        TelegramAlbum.deliver(archive, ffmpeg, (items, first) -> sendBatch(chat, items, first ? caption : null));
    }

    private void sendBatch(long chat, List<Path> items, String caption) throws IOException {
        String boundary = "gluttony-" + UUID.randomUUID();
        var body = new ArrayList<HttpRequest.BodyPublisher>();
        body.add(ofString(part(boundary, "chat_id", Long.toString(chat))));
        var media = new ArrayList<Map<String, Object>>();
        boolean group = items.size() > 1;
        String method = "sendMediaGroup";
        for (Path file : items) {
            String ext = file.toString().substring(file.toString().lastIndexOf('.') + 1);
            boolean video = ext.equals("mp4");
            String type = video ? "video" : "photo";
            String mime = video ? "video/mp4" : ext.equals("png") ? "image/png" : "image/jpeg";
            String field = group ? "item" + media.size() : type;
            if (group) {
                String ref = "attach://" + field;
                var item = new java.util.HashMap<String, Object>();
                item.put("type", type);
                item.put("media", ref);
                if (video) item.put("supports_streaming", true);
                if (media.isEmpty() && caption != null) {
                    item.put("caption", caption);
                    item.put("parse_mode", "HTML");
                }
                media.add(item);
            } else {
                method = video ? "sendVideo" : "sendPhoto";
                if (video) body.add(ofString(part(boundary, "supports_streaming", "true")));
                if (caption != null) body.add(ofString(captionFields(boundary, caption)));
            }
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
