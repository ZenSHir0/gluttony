package com.gluttony.pinterest;

import com.gluttony.core.*;
import com.gluttony.license.MediaLicense;
import com.gluttony.media.MediaFiles;
import com.gluttony.media.CdnSource;
import com.gluttony.media.MediaFiles.Attachment;
import com.gluttony.media.OpenGraph;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

import java.io.IOException;
import java.net.*;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.util.*;
import java.util.regex.Pattern;

import static com.gluttony.core.ExtractionException.Reason.*;

public record PinterestExtractor(MediaFiles.Transport transport, Redirect redirects) implements CdnSource {
    private static final Pattern PIN = Pattern.compile("/pin/(?:[^/]+--)?([0-9]{5,25})(?:/sent)?/?");
    private static final Pattern SCRIPT = Pattern.compile("(?is)<script\\b[^>]*>(.*?)</script>");
    private static final ObjectMapper JSON = new ObjectMapper();
    private static final String PIN_MISSING = "stage=parse reason=pin-not-found";
    private static final int LIMIT = 8 * 1024 * 1024;

    public interface Redirect { URI next(URI url) throws IOException; }

    public static URI redirect(URI url) throws IOException {
        var connection = (HttpURLConnection) url.toURL().openConnection();
        connection.setInstanceFollowRedirects(false);
        connection.setConnectTimeout(10000);
        connection.setReadTimeout(15000);
        try {
            int code = connection.getResponseCode();
            String location = connection.getHeaderField("Location");
            if (code < 300 || code >= 400 || location == null) throw new IOException("Missing pin redirect");
            return url.resolve(location);
        } finally {
            connection.disconnect();
        }
    }

    private static boolean secure(URI url) {
        return "https".equalsIgnoreCase(url.getScheme()) && url.getHost() != null
                && url.getPort() == -1 && url.getRawUserInfo() == null;
    }

    public boolean supports(URI url) {
        if (!secure(url)) return false;
        String host = url.getHost().toLowerCase(Locale.ROOT);
        if (host.equals("pin.it")) return url.getRawPath().matches("/[A-Za-z0-9_-]{3,48}/?");
        return host.matches("(?:(?:www|[a-z]{2})[.])?pinterest[.](?:com|ru|fr|de|ca|it|es|co[.]uk)")
                && PIN.matcher(url.getRawPath()).matches();
    }

    public Format defaultFormat() { return null; }
    public boolean accepts(Format format) { return format == Format.ZIP || format == Format.MP4; }

    public Path extract(URI url, Path dir, Format format) throws IOException, InterruptedException {
        return fetch(url, dir, format).file();
    }

    public Result fetch(URI url, Path dir, Format format) throws IOException, InterruptedException {
        var files = resolveMedia(url, format).files();
        boolean video = files.size() == 1 && !files.getFirst().photo() && format != Format.ZIP;
        return new Result(new MediaFiles(transport).download(files, dir, video), video ? Format.MP4 : Format.ZIP);
    }

    public Media resolveMedia(URI url, Format format) throws IOException, InterruptedException {
        if (!supports(url) || format != null && !accepts(format)) throw new IllegalArgumentException();
        List<Attachment> files;
        try {
            if ("pin.it".equalsIgnoreCase(url.getHost())) {
                String token = url.getRawPath().substring(1).replaceFirst("/$", "");
                URI endpoint = URI.create("https://api.pinterest.com/url_shortener/" + token + "/redirect/");
                try {
                    URI target = redirects.next(endpoint);
                    if (supports(target) && PIN.matcher(target.getRawPath()).matches()) url = target;
                } catch (IOException | IllegalArgumentException ignored) {
                    // Fall back to the original short URL if Pinterest changes its redirect endpoint.
                }
            }
            for (int hop = 0; !PIN.matcher(url.getRawPath()).matches(); hop++) {
                if (hop >= 4) throw new ExtractionException(LOOKUP_FAILED);
                url = redirects.next(url);
                if (!supports(url) && !(secure(url) && "api.pinterest.com".equalsIgnoreCase(url.getHost())
                        && url.getRawPath().startsWith("/url_shortener/"))) throw new ExtractionException(LOOKUP_FAILED);
            }
            var match = PIN.matcher(url.getRawPath());
            if (!match.matches()) throw new ExtractionException(LOOKUP_FAILED);
            String id = match.group(1);
            files = lookup(id, format == Format.MP4);
        } catch (ExtractionException e) {
            throw e;
        } catch (IOException | IllegalArgumentException e) {
            throw new ExtractionException(LOOKUP_FAILED, e, "stage=pin-lookup");
        }
        boolean video = files.size() == 1 && !files.getFirst().photo() && format != Format.ZIP;
        if (format == Format.MP4 && !video) throw new ExtractionException(NO_MEDIA);
        return new Media(files);
    }

    private List<Attachment> lookup(String id, boolean requireVideo) throws IOException, InterruptedException {
        URI page = URI.create("https://www.pinterest.com/pin/" + id + "/");
        for (int attempt = 1; ; attempt++) {
            try (var in = transport.open(page)) {
                byte[] bytes = in.readNBytes(LIMIT + 1);
                if (bytes.length > LIMIT) throw new ExtractionException(TOO_LARGE);
                return parse(new String(bytes, StandardCharsets.UTF_8), id, requireVideo);
            } catch (ExtractionException e) {
                if (attempt >= 3 || !PIN_MISSING.equals(e.diagnostic())) throw e;
            }
            Thread.sleep(250L * attempt);
        }
    }

    private List<Attachment> parse(String html, String id, boolean requireVideo) throws IOException {
        var meta = OpenGraph.read(html);
        var scripts = SCRIPT.matcher(html);
        var matches = new ArrayList<JsonNode>();
        while (scripts.find()) {
            String body = scripts.group(1).strip();
            if (!body.contains(id)) continue;
            // Relay passes a URL-encoded key and a JSON payload. Never evaluate JavaScript.
            if (body.startsWith("window.__PWS_RELAY_REGISTER_COMPLETED_REQUEST__(")) {
                int start = body.indexOf('{');
                int end = body.lastIndexOf('}');
                if (start < 0 || end <= start) continue;
                body = body.substring(start, end + 1);
            }
            if (!(body.startsWith("{") || body.startsWith("["))) continue;
            try {
                find(JSON.readTree(body), id, matches);
            } catch (tools.jackson.core.JacksonException ignored) {
                // Inline scripts can contain non-JSON data.
            }
        }
        // For repins og:url can identify the original while app links identify the shared pin.
        JsonNode pin = JSON.createObjectNode();
        int best = 0;
        for (var candidate : matches) {
            int rank = rank(candidate);
            if (rank > best) {
                pin = candidate;
                best = rank;
            }
        }
        if (best == 0 && !meta.getOrDefault("og:url", "").contains("/pin/" + id + "/")
                && !Pattern.compile("(?i)<link\\b[^>]{0,2048}\\shref=[\"']ios-app://429047995/pinterest/pin/"
                        + id + "/?[\"']").matcher(html).find())
            throw new ExtractionException(LOOKUP_FAILED, null, PIN_MISSING);
        String caption = pin.path("description").asString(meta.getOrDefault("og:description", ""));
        var slots = slots(pin);
        if (slots.isArray() && !slots.isEmpty()) {
            if (slots.size() > 35) throw new ExtractionException(TOO_LARGE);
            var items = new ArrayList<Attachment>();
            for (var slot : slots) items.add(item(slot, Map.of(), caption));
            return items;
        }
        if (requireVideo || videoHint(pin, meta)) {
            String src = videoUrl(pin, meta);
            if (src.isEmpty()) {
                var detail = videoDetail(id);
                src = videoUrl(detail, Map.of());
                caption = detail.path("description").asString(caption);
            }
            return List.of(video(src, caption));
        }
        return List.of(item(pin, meta, caption));
    }

    private JsonNode videoDetail(String id) throws IOException {
        String data = JSON.writeValueAsString(Map.of("options", Map.of("id", id, "field_set_key", "unauth_react_main_pin")));
        URI endpoint = URI.create("https://www.pinterest.com/resource/PinResource/get/?data="
                + URLEncoder.encode(data, StandardCharsets.UTF_8));
        try (var in = transport.open(endpoint)) {
            byte[] bytes = in.readNBytes(LIMIT + 1);
            if (bytes.length > LIMIT) throw new ExtractionException(TOO_LARGE);
            var detail = JSON.readTree(bytes).path("resource_response").path("data");
            if (!matchesId(detail, id)) throw new ExtractionException(NO_MEDIA);
            return detail;
        } catch (tools.jackson.core.JacksonException e) {
            throw new ExtractionException(LOOKUP_FAILED, e, "stage=pin-video-detail");
        }
    }

    private static boolean matchesId(JsonNode node, String id) {
        return id.equals(node.path("entityId").asString(node.path("id").asString("")));
    }

    private static void find(JsonNode node, String id, List<JsonNode> matches) {
        if (!node.isContainer()) return;
        if (matchesId(node, id) || isVideoObject(node) && referencesPin(node, id)) matches.add(node);
        for (var child : node) find(child, id, matches);
    }

    private static boolean isVideoObject(JsonNode node) {
        return "VideoObject".equalsIgnoreCase(node.path("@type").asString(""));
    }

    private static boolean referencesPin(JsonNode node, String id) {
        for (String key : List.of("url", "@id", "mainEntityOfPage")) {
            var value = node.path(key);
            String page = value.isObject() ? value.path("@id").asString("") : value.asString("");
            if (page.matches("https://(?:[a-z]+[.])?pinterest[.](?:com|ru)/pin/" + id + "/?(?:[?#].*)?"))
                return true;
        }
        return false;
    }

    private static JsonNode slots(JsonNode pin) {
        var slots = pin.path("carousel_data").path("carousel_slots");
        return slots.isArray() ? slots : pin.path("carouselData").path("carouselSlots");
    }

    private static int rank(JsonNode pin) {
        if (slots(pin).isArray() && !slots(pin).isEmpty()) return 4;
        if (!videoUrl(pin, Map.of()).isEmpty()) return 3;
        if (videoHint(pin, Map.of())) return 2;
        return pin.has("imageLargeUrl") || pin.has("images") || pin.has("images_736x") ? 1 : 0;
    }

    private static List<JsonNode> videoSources(JsonNode pin) {
        var sources = new ArrayList<JsonNode>();
        for (String key : List.of("videos", "video", "videoList", "video_list")) {
            if (pin.path(key).isContainer() && !pin.path(key).isEmpty()) sources.add(pin.path(key));
        }
        for (String key : List.of("story_pin_data", "storyPinData")) {
            for (var page : pin.path(key).path("pages")) {
                for (var block : page.path("blocks")) {
                    if (block.path("video").isObject()) sources.add(block.path("video"));
                }
            }
        }
        return sources;
    }

    private static boolean videoHint(JsonNode pin, Map<String,String> meta) {
        return isVideoObject(pin) || !videoSources(pin).isEmpty() || pin.path("isVideo").asBoolean(false)
                || pin.path("is_video").asBoolean(false) || pin.hasNonNull("videoUrl") || pin.hasNonNull("video_url")
                || pin.path("videoDuration").asDouble(0) > 0 || pin.path("video_duration").asDouble(0) > 0
                || pin.path("pinType").asString("").toLowerCase(Locale.ROOT).contains("video")
                || "video".equalsIgnoreCase(pin.path("type").asString(""))
                || meta.keySet().stream().anyMatch(key -> key.equals("og:video") || key.startsWith("og:video:"))
                || meta.getOrDefault("og:type", "").contains("video");
    }

    private static boolean mp4(String url) {
        return url.matches("(?i)https://[a-z0-9._-]+[.]pinimg[.]com/[^?#]+[.]mp4(?:[?].*)?");
    }

    private static String videoUrl(JsonNode pin, Map<String,String> meta) {
        // Only inspect video fields belonging to this pin, never recommendations or poster URLs.
        for (var source : videoSources(pin)) {
            var variants = source.path("video_list");
            if (!variants.isContainer()) variants = source.path("videoList");
            if (!variants.isContainer()) variants = source;
            String best = "";
            int width = -1;
            for (var variant : variants) {
                String url = variant.path("url").asString("");
                int w = variant.path("width").asInt(0);
                if (w > width && mp4(url)) {
                    width = w;
                    best = url;
                }
            }
            if (!best.isEmpty()) return best;
            if (mp4(source.path("url").asString(""))) return source.path("url").asString();
        }
        if (isVideoObject(pin) && mp4(pin.path("contentUrl").asString(""))) return pin.path("contentUrl").asString();
        for (String key : List.of("videoUrl", "video_url")) {
            String url = pin.path(key).asString("");
            if (mp4(url)) return url;
        }
        for (String key : List.of("og:video:secure_url", "og:video:url", "og:video")) {
            String url = meta.getOrDefault(key, "");
            if (mp4(url)) return url;
        }
        return "";
    }

    private static Attachment video(String src, String caption) throws ExtractionException {
        if (src.isEmpty()) throw new ExtractionException(NO_MEDIA, null, "stage=pin-video reason=no-mp4");
        MediaLicense.requireForVideo(caption);
        return attachment(src, false);
    }

    private static Attachment item(JsonNode pin, Map<String,String> meta, String caption) throws ExtractionException {
        if (videoHint(pin, meta)) return video(videoUrl(pin, meta), caption);
        String src = pin.path("images").path("orig").path("url").asString(
                pin.path("imageLargeUrl").asString(pin.path("images_736x").path("url")
                        .asString(meta.getOrDefault("og:image", ""))));
        return attachment(src, true);
    }

    private static Attachment attachment(String src, boolean photo) throws ExtractionException {
        if (src.isBlank()) throw new ExtractionException(NO_MEDIA);
        URI uri = URI.create(src);
        if (!secure(uri) || !uri.getHost().toLowerCase(Locale.ROOT).endsWith(".pinimg.com"))
            throw new ExtractionException(LOOKUP_FAILED);
        return new Attachment(uri, photo);
    }
}
