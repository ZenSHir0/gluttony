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

    String botId() {
        var matcher = java.util.regex.Pattern.compile("/bot([0-9]+):").matcher(base.getPath());
        return matcher.find() ? matcher.group(1) : "test";
    }

    void registerCommands(boolean gateway, long admin, boolean setup) throws IOException {
        var commands = new ArrayList<>(setup ? List.of("id") :
                List.of("scsearch", "mp3", "mp4", "direct", "menu", "help", "start", "cancel", "id"));
        if (gateway && !setup) commands.addAll(List.of("subscribe", "unsubscribe"));
        setCommands(Map.of("type", "all_private_chats"), commands);
        if (gateway && admin > 0) {
            commands.addAll(List.of("admin", "status", "users", "bans", "ban", "unban", "broadcast",
                    "cancelbroadcast", "restart", "stop", "resume"));
            setCommands(Map.of("type", "chat", "chat_id", admin), commands);
        }
    }

    private void setCommands(Map<String, Object> scope, List<String> names) throws IOException {
        var commands = names.stream().map(name -> Map.of("command", name,
                "description", com.gluttony.core.Messages.text("command." + name))).toList();
        request("setMyCommands", Map.of("scope", scope, "commands", commands));
    }

    JsonNode updates(long offset) throws IOException {
        return request("getUpdates", Map.of("offset", offset, "limit", 20, "timeout", 25,
                "allowed_updates", new String[]{"message", "callback_query", "inline_query"}));
    }

    void menu(long chat, long message, String page, String name) throws IOException {
        request(message > 0 ? "editMessageText" : "sendMessage", BotMenu.screen(chat, message, page, name));
    }

    void tracks(long chat, String text, List<List<Map<String, String>>> rows) throws IOException {
        request("sendMessage", Map.of("chat_id", chat, "text", text, "reply_markup", Map.of("inline_keyboard", rows)));
    }

    void inlineNotice(String id, String key) throws IOException {
        request("answerInlineQuery", Map.of("inline_query_id", id, "results", List.of(),
                "cache_time", 0, "is_personal", true, "next_offset", "",
                "button", Map.of("text", com.gluttony.core.Messages.text(key), "start_parameter", "scsearch")));
    }

    void inlineResults(String id, List<Map<String,Object>> results) throws IOException {
        if (results.isEmpty()) {
            inlineNotice(id, "sc.inline.empty");
            return;
        }
        inlinePage(id, results, "", true);
    }

    void inlinePage(String id, List<Map<String,Object>> results, String next, boolean complete) throws IOException {
        request("answerInlineQuery", Map.of("inline_query_id", id, "results", results,
                "cache_time", complete ? 12 : 0, "is_personal", true, "next_offset", next));
    }

    String archiveAudio(long chat, String link) throws IOException {
        return request("sendAudio", Map.of("chat_id", chat, "audio", link, "disable_notification", true))
                .path("audio").path("file_id").asString("");
    }

    void answer(String callback, String notice) throws IOException {
        request("answerCallbackQuery", notice == null ? Map.of("callback_query_id", callback)
                : Map.of("callback_query_id", callback, "text", notice));
    }

    long text(long chat, String text) throws IOException {
        return request("sendMessage", Map.of("chat_id", chat, "text", text)).path("message_id").asLong(0);
    }

    void delete(long chat, long message) throws IOException {
        if (message > 0) request("deleteMessage", Map.of("chat_id", chat, "message_id", message));
    }

    private static Map<String,?> renameButton() {
        var button = Map.of("text", com.gluttony.core.Messages.text("rename.button"), "callback_data", "rename");
        return Map.of("inline_keyboard", List.of(List.of(button)));
    }

    void postCards(long chat, List<String> cards) throws IOException {
        for (String card : cards) {
            request("sendMessage", Map.of("chat_id", chat, "text", card, "parse_mode", "HTML",
                    "link_preview_options", Map.of("is_disabled", true)));
        }
    }

    void downloadButton(long chat, String text, String url, boolean video) throws IOException {
        var button = Map.of("text", com.gluttony.core.Messages.text("download.button"), "url", url);
        if (video) {
            String watch = url + "/watch";
            String label = com.gluttony.core.Messages.text("download.watch");
            var play = Map.of("text", label, "web_app", Map.of("url", watch));
            try {
                request("sendMessage", Map.of("chat_id", chat, "text", text,
                        "link_preview_options", Map.of("url", watch, "prefer_large_media", true, "show_above_text", true),
                        "reply_markup", Map.of("inline_keyboard", java.util.List.of(java.util.List.of(play, button)))));
            } catch (IOException e) {
                if (!"Telegram HTTP 400".equals(e.getMessage())) throw e;
                var fallback = Map.of("text", label, "url", watch);
                request("sendMessage", Map.of("chat_id", chat, "text", text,
                        "reply_markup", Map.of("inline_keyboard", java.util.List.of(java.util.List.of(fallback, button)))));
            }
            return;
        }
        request("sendMessage", Map.of("chat_id", chat, "text", text,
                "reply_markup", Map.of("inline_keyboard", java.util.List.of(java.util.List.of(button)))));
    }

    private JsonNode request(String method, Map<String, ?> data) throws IOException {
        return send(method, "application/json", ofByteArray(json.writeValueAsBytes(data)), 45);
    }

    record Batch(List<Map<String,Object>> files, String caption, long messageId) {}

    private static Batch reusable(JsonNode result, String caption) {
        var files = new ArrayList<Map<String,Object>>();
        for (var message : result.isArray() ? result : List.of(result)) {
            String type = message.has("animation") ? "animation" : message.has("photo") ? "photo" : message.has("audio") ? "audio" : "video";
            var file = message.path(type);
            if (file.isArray()) file = file.path(file.size() - 1);
            String id = file.path("file_id").asString("");
            if (id.isBlank()) return new Batch(List.of(), null, 0);
            var item = new java.util.HashMap<String,Object>();
            item.put("type", type);
            item.put("media", id);
            if (type.equals("video")) item.put("supports_streaming", true);
            if (files.isEmpty() && caption != null) {
                item.put("caption", caption);
                item.put("parse_mode", "HTML");
            }
            files.add(item);
        }
        return new Batch(files, caption, result.path("message_id").asLong(0));
    }

    void directLinks(long chat, List<com.gluttony.media.MediaFiles.Attachment> files) throws IOException {
        var message = new StringBuilder(com.gluttony.core.Messages.text("direct.ready"));
        int index = 0;
        for (var file : files) {
            String url = file.url().toASCIIString();
            String line = "\n\n" + (++index) + ". " + url;
            if (message.length() + line.length() > 4000) {
                directText(chat, message.toString());
                message.setLength(0);
            }
            message.append(line);
        }
        directText(chat, message.toString());
    }

    private void directText(long chat, String text) throws IOException {
        request("sendMessage", Map.of("chat_id", chat, "text", text.strip(),
                "link_preview_options", Map.of("is_disabled", true)));
    }

    Batch remote(long chat, List<com.gluttony.media.MediaFiles.Attachment> files, String caption) throws IOException {
        var media = new ArrayList<Map<String,Object>>();
        for (var file : files) {
            var item = new java.util.HashMap<String,Object>();
            String type = file.photo() ? "photo" : file.animation() ? "animation" : "video";
            item.put("type", type);
            item.put("media", file.url().toASCIIString());
            if (type.equals("video")) item.put("supports_streaming", true);
            if (media.isEmpty() && caption != null) {
                item.put("caption", caption);
                item.put("parse_mode", "HTML");
            }
            media.add(item);
        }
        if (media.size() > 1)
            return reusable(request("sendMediaGroup", Map.of("chat_id", chat, "media", media)), caption);
        var single = media.getFirst();
        String type = (String) single.remove("type");
        single.put(type, single.remove("media"));
        single.put("chat_id", chat);
        return reusable(request("send" + Character.toUpperCase(type.charAt(0)) + type.substring(1), single), caption);
    }

    long resend(long chat, List<Batch> batches) throws IOException {
        long audioMessage = 0;
        for (var batch : batches) {
            if (batch.files().size() > 1) {
                request("sendMediaGroup", Map.of("chat_id", chat, "media", batch.files()));
            } else {
                var fields = new java.util.HashMap<>(batch.files().getFirst());
                String type = (String) fields.remove("type");
                fields.put(type, fields.remove("media"));
                fields.put("chat_id", chat);
                if (type.equals("audio")) fields.put("reply_markup", renameButton());
                var sent = request("send" + Character.toUpperCase(type.charAt(0)) + type.substring(1), fields);
                if (type.equals("audio")) audioMessage = sent.path("message_id").asLong(0);
            }
        }
        return audioMessage;
    }

    long renamed(long chat, Path file, AudioTags tags) throws IOException {
        Path copy = java.nio.file.Files.createTempFile(file.getParent(), "rename-", ".mp3");
        List<Batch> sent;
        try {
            var process = new ProcessBuilder(ffmpeg, "-nostdin", "-v", "error", "-y",
                    "-protocol_whitelist", "file", "-i", file.toAbsolutePath().toString(),
                    "-map", "0:a:0", "-map", "0:v:0?", "-c", "copy", "-map_metadata", "-1",
                    "-metadata", "title=" + tags.title(), "-metadata", "artist=" + tags.artist(), "-id3v2_version", "3", copy.toAbsolutePath().toString())
                    .redirectError(ProcessBuilder.Redirect.DISCARD).start();
            try {
                if (!process.waitFor(30, java.util.concurrent.TimeUnit.SECONDS) || process.exitValue() != 0)
                    throw new IOException("Cannot update MP3 tags");
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                throw new IOException(e);
            } finally {
                if (process.isAlive()) process.destroyForcibly();
            }
            sent = sendFile(chat, copy, Format.MP3, null, tags);
        } finally {
            java.nio.file.Files.deleteIfExists(copy);
        }
        if (sent.isEmpty() || sent.getFirst().messageId() <= 0) throw new IOException("Missing Telegram audio confirmation");
        return sent.getFirst().messageId();
    }

    List<Batch> upload(long chat, Path file, Format format, String caption) throws IOException {
        if (format != Format.MP4) {
            return sendFile(chat, file, format, caption, null);
        }
        Path prepared = TelegramVideo.prepare(ffmpeg, file);
        try {
            if (isAnimation(prepared)) {
                Batch batch = sendBatch(chat, List.of(prepared), caption);
                return batch.files().isEmpty() ? List.of() : List.of(batch);
            }
            return sendFile(chat, prepared, format, caption, null);
        } finally {
            java.nio.file.Files.deleteIfExists(prepared);
        }
    }

    private List<Batch> sendFile(long chat, Path file, Format format, String caption, AudioTags renamed) throws IOException {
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
            var tags = renamed != null ? renamed : AudioTags.read(file.toAbsolutePath().getParent());
            fields += part(boundary, "reply_markup", json.writeValueAsString(renameButton()));
            String title = tags.title();
            if (!title.isBlank()) fields += part(boundary, "title", title);
            if (!tags.artist().isBlank()) fields += part(boundary, "performer", tags.artist());
        }
        var body = new ArrayList<HttpRequest.BodyPublisher>();
        body.add(ofString(fields));
        Path cover = file.resolveSibling("cover.jpg");
        if (format == Format.MP3 && java.nio.file.Files.isRegularFile(cover) && java.nio.file.Files.size(cover) < 200000) {
            body.add(ofString("--" + boundary + "\r\nContent-Disposition: form-data; name=\"thumbnail\"; filename=\"cover.jpg\"\r\nContent-Type: image/jpeg\r\n\r\n"));
            body.add(ofFile(cover));
            body.add(ofString("\r\n"));
        }
        String filename = (renamed == null ? "gluttony" : renamed.title()) + "." + format.extension();
        String prefix = "--" + boundary + "\r\nContent-Disposition: form-data; name=\"" + field
                + "\"; filename=\"" + filename + "\"\r\nContent-Type: " + format.mime + "\r\n\r\n";
        String method = "send" + Character.toUpperCase(field.charAt(0)) + field.substring(1);
        body.add(ofString(prefix));
        body.add(ofFile(file));
        body.add(ofString("\r\n--" + boundary + "--\r\n"));
        long started = System.nanoTime();
        JsonNode result;
        try {
            result = send(method, "multipart/form-data; boundary=" + boundary,
                    concat(body.toArray(HttpRequest.BodyPublisher[]::new)), 180);
        } finally {
            System.getLogger(TelegramApi.class.getName()).log(System.Logger.Level.INFO,
                    "timing job=" + file.toAbsolutePath().getParent().getFileName() + " method=" + method
                    + " telegramMs=" + (System.nanoTime() - started) / 1_000_000);
        }
        Batch batch = reusable(result, caption);
        return batch.files().isEmpty() ? List.of() : List.of(batch);
    }

    private static String captionFields(String boundary, String caption) {
        return part(boundary, "caption", caption) + part(boundary, "parse_mode", "HTML");
    }

    private static boolean isAnimation(Path file) {
        return file.getFileName().toString().endsWith("-animation.mp4");
    }

    List<Batch> album(long chat, Path archive, String caption) throws IOException {
        var batches = new ArrayList<Batch>();
        TelegramAlbum.deliver(archive, ffmpeg, (items, first) -> {
            // Telegram doesn't accept animations in sendMediaGroup. Preserve attachment order.
            for (int start = 0; start < items.size();) {
                int end = start + 1;
                if (!isAnimation(items.get(start))) {
                    while (end < items.size() && !isAnimation(items.get(end))) end++;
                }
                batches.add(sendBatch(chat, items.subList(start, end), first && start == 0 ? caption : null));
                start = end;
            }
        });
        return batches.stream().anyMatch(b -> b.files().isEmpty()) ? List.of() : batches;
    }

    private Batch sendBatch(long chat, List<Path> items, String caption) throws IOException {
        String boundary = "gluttony-" + UUID.randomUUID();
        var body = new ArrayList<HttpRequest.BodyPublisher>();
        body.add(ofString(part(boundary, "chat_id", Long.toString(chat))));
        var media = new ArrayList<Map<String, Object>>();
        boolean group = items.size() > 1;
        String method = "sendMediaGroup";
        for (Path file : items) {
            String ext = file.toString().substring(file.toString().lastIndexOf('.') + 1);
            boolean video = ext.equals("mp4");
            String type = isAnimation(file) ? "animation" : video ? "video" : "photo";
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
                method = isAnimation(file) ? "sendAnimation" : video ? "sendVideo" : "sendPhoto";
                if (video && !isAnimation(file)) body.add(ofString(part(boundary, "supports_streaming", "true")));
                if (caption != null) body.add(ofString(captionFields(boundary, caption)));
            }
            body.add(ofString("--" + boundary + "\r\nContent-Disposition: form-data; name=\"" + field
                    + "\"; filename=\"" + field + "." + ext + "\"\r\nContent-Type: " + mime + "\r\n\r\n"));
            body.add(ofFile(file));
            body.add(ofString("\r\n"));
        }
        if (group) body.add(1, ofString(part(boundary, "media", json.writeValueAsString(media))));
        body.add(ofString("--" + boundary + "--\r\n"));
        JsonNode result = send(method, "multipart/form-data; boundary=" + boundary,
                concat(body.toArray(HttpRequest.BodyPublisher[]::new)), 300);
        return reusable(result, caption);
    }

    private static String part(String boundary, String name, String value) {
        return "--" + boundary + "\r\nContent-Disposition: form-data; name=\"" + name + "\"\r\n\r\n" + value + "\r\n";
    }

    private long nextSend = System.nanoTime();

    private synchronized long reserveSend() {
        long now = System.nanoTime();
        long delay = Math.max(0, nextSend - now);
        nextSend = now + delay + 70_000_000L;
        return delay;
    }

    private JsonNode send(String method, String type, HttpRequest.BodyPublisher body, int timeout) throws IOException {
        var request = HttpRequest.newBuilder(base.resolve(method)).timeout(Duration.ofSeconds(timeout))
                .header("Content-Type", type).POST(body).build();
        try {
            boolean outgoing = !method.equals("getUpdates");
            if (outgoing) java.util.concurrent.TimeUnit.NANOSECONDS.sleep(reserveSend());
            var response = client.send(request, HttpResponse.BodyHandlers.ofByteArray());
            if (outgoing && response.statusCode() == 429) {
                int wait = json.readTree(response.body()).path("parameters").path("retry_after").asInt(1);
                if (wait > 0 && wait <= 60) {
                    Thread.sleep(wait * 1000L);
                    java.util.concurrent.TimeUnit.NANOSECONDS.sleep(reserveSend());
                    response = client.send(request, HttpResponse.BodyHandlers.ofByteArray());
                }
            }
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
