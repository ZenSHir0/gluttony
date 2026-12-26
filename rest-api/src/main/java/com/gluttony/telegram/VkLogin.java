package com.gluttony.telegram;

import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.*;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

import java.io.IOException;
import java.net.URI;
import java.net.URLEncoder;
import java.net.http.*;
import java.security.*;
import java.time.*;
import java.util.*;
import java.util.stream.Collectors;
import static java.nio.charset.StandardCharsets.UTF_8;

@RestController
final class VkLogin {
    private static final String AUTH = "https://id.vk.com/oauth2/auth";
    private static final SecureRandom RANDOM = new SecureRandom();
    private final String app;
    private final String callback;
    private final Transport transport;
    private final Clock clock;
    private Pending pending;
    private Session session;

    private record Pending(String state, String verifier, Instant until, String code, String device, String pin) {}
    private record Session(String token, long user, Instant until) {}
    interface Transport { JsonNode post(String url, Map<String,String> form) throws IOException; }

    @Autowired
    VkLogin(@Value("${gluttony.vk.appid:}") String app, @Value("${gluttony.publicorigin:}") String origin) {
        this(app, origin, http(), Clock.systemUTC());
    }

    VkLogin(String app, String origin, Transport transport, Clock clock) {
        this.app = app;
        this.callback = origin.replaceFirst("/+$", "") + "/vk/callback";
        this.transport = transport;
        this.clock = clock;
    }

    private static String form(Map<String,String> fields) {
        return fields.entrySet().stream().map(e -> e.getKey() + "=" + URLEncoder.encode(e.getValue(), UTF_8))
                .collect(Collectors.joining("&"));
    }

    private static Transport http() {
        var client = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(6)).build();
        var json = new ObjectMapper();
        return (url, fields) -> {
            var request = HttpRequest.newBuilder(URI.create(url)).timeout(Duration.ofSeconds(12))
                    .header("Content-Type", "application/x-www-form-urlencoded")
                    .POST(HttpRequest.BodyPublishers.ofString(form(fields))).build();
            try {
                var response = client.send(request, HttpResponse.BodyHandlers.ofByteArray());
                if (response.statusCode() != 200) throw new IOException("VK HTTP " + response.statusCode());
                return json.readTree(response.body());
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                throw new IOException("VK request interrupted");
            }
        };
    }

    private static String random() {
        byte[] bytes = new byte[32];
        RANDOM.nextBytes(bytes);
        return Base64.getUrlEncoder().withoutPadding().encodeToString(bytes);
    }

    synchronized String begin() {
        if (!app.matches("[1-9][0-9]{0,15}") || !callback.matches("https://[a-zA-Z0-9.-]+/vk/callback")) return null;
        String verifier = random();
        String challenge;
        try {
            challenge = Base64.getUrlEncoder().withoutPadding().encodeToString(
                    MessageDigest.getInstance("SHA-256").digest(verifier.getBytes(UTF_8)));
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException(e);
        }
        pending = new Pending(random(), verifier, clock.instant().plusSeconds(300), null, null, null);
        return "https://id.vk.com/authorize?" + form(Map.of("client_id", app, "redirect_uri", callback,
                "response_type", "code", "state", pending.state(), "code_challenge", challenge,
                "code_challenge_method", "S256", "scope", "vkid.personal_info"));
    }

    @GetMapping(value="/vk/callback", produces="text/plain;charset=UTF-8")
    synchronized ResponseEntity<String> callback(@RequestParam Map<String,String> query) {
        String code = query.getOrDefault("code", "");
        String device = query.getOrDefault("device_id", "");
        boolean valid = pending != null && pending.pin() == null && pending.until().isAfter(clock.instant())
                && pending.state().equals(query.get("state")) && !query.containsKey("error")
                && !code.isBlank() && code.length() <= 2048 && !device.isBlank() && device.length() <= 512;
        String body = "Вход не подтверждён или ссылка устарела. Начни заново через /vk_login.";
        if (valid) {
            String pin = Integer.toString(10000000 + RANDOM.nextInt(90000000));
            pending = new Pending(pending.state(), pending.verifier(), pending.until(), code, device, pin);
            body = "Если ты сам начал вход, отправь своему боту команду ниже. Никому её не пересылай.\n\n/vk_confirm " + pin;
        }
        return ResponseEntity.status(valid ? 200 : 400).header("Cache-Control", "no-store")
                .header("Referrer-Policy", "no-referrer").header("X-Content-Type-Options", "nosniff").body(body);
    }

    synchronized String command(String text) throws IOException {
        if (text.equals("/vk_logout")) {
            pending = null;
            session = null;
            return "Бот удалил локальную сессию VK и отменил ожидающий вход.";
        }
        if (text.startsWith("/vk_confirm ")) {
            var p = pending;
            pending = null;
            if (p == null || !p.until().isAfter(clock.instant()) || !text.substring(12).strip().equals(p.pin()))
                return "Подтверждение недействительно. Начни заново через /vk_login.";
            var result = transport.post(AUTH, Map.of("grant_type", "authorization_code", "client_id", app,
                    "code", p.code(), "code_verifier", p.verifier(), "device_id", p.device(),
                    "state", p.state(), "redirect_uri", callback));
            String token = result.path("access_token").asString("");
            long user = result.path("user_id").asLong(0);
            long ttl = result.path("expires_in").asLong(0);
            if (token.isBlank() || user <= 0 || ttl <= 0 || !p.state().equals(result.path("state").asString(p.state())))
                return "VK ID отклонил вход. Проверь ID приложения и адрес возврата. /vk_login";
            session = new Session(token, user, clock.instant().plusSeconds(Math.min(3600, ttl)));
            return "Вход выполнен. VK ID " + user + "\n/vk_music — треки\n/vk_playlists — плейлисты\n/vk_logout — выйти";
        }
        if (!text.equals("/vk_music") && !text.equals("/vk_playlists") && !text.equals("/vk_status"))
            return "/vk_login · /vk_status · /vk_music · /vk_playlists · /vk_logout";
        if (session == null || !session.until().isAfter(clock.instant())) {
            session = null;
            return "Нет активной сессии VK. /vk_login";
        }
        if (text.equals("/vk_status")) return "VK ID " + session.user() + " подключён до " + session.until();
        boolean music = text.equals("/vk_music");
        var data = transport.post("https://api.vk.com/method/" + (music ? "audio.get" : "audio.getPlaylists"),
                Map.of("access_token", session.token(), "v", "5.199", "owner_id", Long.toString(session.user()), "count", "10"));
        if (data.has("error")) {
            int error = data.path("error").path("error_code").asInt(-1);
            if (error == 5) { session = null; return "VK отклонил токен (5). /vk_login"; }
            return "VK API, ошибка " + error + ". " + switch (error) {
                case 3 -> "Метод недоступен.";
                case 7, 15, 201 -> "Нет доступа к аудиобиблиотеке с правами этого приложения.";
                case 6 -> "Слишком много запросов. Попробуй позже.";
                default -> "Не удалось получить список.";
            };
        }
        var result = data.path("response");
        var items = result.path("items");
        if (!items.isArray()) return "VK вернул неизвестный формат списка.";
        var out = new StringBuilder(music ? "Треки" : "Плейлисты").append(" · всего ").append(result.path("count").asInt(items.size()));
        for (int i = 0; i < Math.min(10, items.size()); i++) {
            var item = items.path(i);
            String line = (music ? item.path("artist").asString("") + " — " : "") + item.path("title").asString("Без названия");
            out.append("\n").append(i + 1).append(". ").append(line.replaceAll("\\R", " ").codePoints().limit(180)
                    .collect(StringBuilder::new, StringBuilder::appendCodePoint, StringBuilder::append).toString());
        }
        return out.toString();
    }
}
