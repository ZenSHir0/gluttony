package com.gluttony.pinterest;

import com.gluttony.core.*;
import com.gluttony.license.MediaLicense;
import com.gluttony.media.MediaFiles;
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

public record PinterestExtractor(MediaFiles.Transport transport, Redirect redirects) implements Extractor {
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
            files = lookup(id);
        } catch (ExtractionException e) {
            throw e;
        } catch (IOException | IllegalArgumentException e) {
            throw new ExtractionException(LOOKUP_FAILED, e, "stage=pin-lookup");
        }
        boolean video = files.size() == 1 && !files.getFirst().photo() && format != Format.ZIP;
        if (format == Format.MP4 && !video) throw new ExtractionException(NO_MEDIA);
        return new Result(new MediaFiles(transport).download(files, dir, video), video ? Format.MP4 : Format.ZIP);
    }

    private List<Attachment> lookup(String id) throws IOException, InterruptedException {
        URI page = URI.create("https://www.pinterest.com/pin/" + id + "/");
        for (int attempt = 1; ; attempt++) {
            try (var in = transport.open(page)) {
                byte[] bytes = in.readNBytes(LIMIT + 1);
                if (bytes.length > LIMIT) throw new ExtractionException(TOO_LARGE);
                return parse(new String(bytes, StandardCharsets.UTF_8), id);
            } catch (ExtractionException e) {
                if (attempt >= 3 || !PIN_MISSING.equals(e.diagnostic())) throw e;
            }
            Thread.sleep(250L * attempt);
        }
    }

    private static List<Attachment> parse(String html, String id) throws IOException {
        var meta = OpenGraph.read(html);
        var scripts = SCRIPT.matcher(html);
        JsonNode pin = JSON.createObjectNode();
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
                var found = find(JSON.readTree(body), id);
                if (found != null) {
                    pin = found;
                    break;
                }
            } catch (tools.jackson.core.JacksonException ignored) {
                // Inline scripts can contain non-JSON data.
            }
        }
        // For repins og:url can identify the original while app links identify the shared pin.
        if (pin.isEmpty() && !meta.getOrDefault("og:url", "").contains("/pin/" + id + "/")
                && !Pattern.compile("(?i)<link\\b[^>]{0,2048}\\shref=[\"']ios-app://429047995/pinterest/pin/"
                        + id + "/?[\"']").matcher(html).find())
            throw new ExtractionException(LOOKUP_FAILED, null, PIN_MISSING);
        String caption = pin.path("description").asString(meta.getOrDefault("og:description", ""));
        var slots = pin.path("carousel_data").path("carousel_slots");
        if (!slots.isArray()) slots = pin.path("carouselData").path("carouselSlots");
        if (slots.isArray()) {
            if (slots.size() > 35) throw new ExtractionException(TOO_LARGE);
            var items = new ArrayList<Attachment>();
            for (var slot : slots) items.add(item(slot, Map.of(), caption));
            return items;
        }
        return List.of(item(pin, meta, caption));
    }

    private static JsonNode find(JsonNode node, String id) {
        if (id.equals(node.path("entityId").asString(node.path("id").asString("")))
                && (node.has("imageLargeUrl") || node.has("images") || node.has("videos") || node.has("carousel_data")
                    || node.has("carouselData") || node.has("images_736x")))
            return node;
        if (node.isContainer()) for (var child : node) {
            JsonNode result = find(child, id);
            if (result != null) return result;
        }
        return null;
    }

    private static Attachment item(JsonNode pin, Map<String,String> meta, String caption) throws ExtractionException {
        var videos = pin.path("videos");
        boolean video = videos.isObject() || meta.containsKey("og:video") || meta.containsKey("og:video:url")
                || meta.getOrDefault("og:type", "").contains("video");
        String src;
        if (video) {
            MediaLicense.requireForVideo(caption);
            src = meta.getOrDefault("og:video:url", meta.getOrDefault("og:video", ""));
            var variants = videos.path("video_list");
            if (variants.isMissingNode()) variants = videos.path("videoList");
            int best = -1;
            for (var variant : variants) {
                String url = variant.path("url").asString("");
                int width = variant.path("width").asInt(0);
                if (url.matches(".*[.]mp4([?].*)?") && width > best) {
                    best = width;
                    src = url;
                }
            }
        } else {
            src = pin.path("images").path("orig").path("url").asString(
                    pin.path("imageLargeUrl").asString(pin.path("images_736x").path("url")
                            .asString(meta.getOrDefault("og:image", ""))));
        }
        if (src.isBlank()) throw new ExtractionException(NO_MEDIA);
        URI uri = URI.create(src);
        if (!secure(uri) || !uri.getHost().toLowerCase(Locale.ROOT).endsWith(".pinimg.com"))
            throw new ExtractionException(LOOKUP_FAILED);
        return new Attachment(uri, !video);
    }
}
