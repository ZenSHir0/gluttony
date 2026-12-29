package com.gluttony.instagram;

import com.gluttony.core.ExtractionException;
import com.gluttony.core.Format;
import com.gluttony.license.MediaLicense;
import com.gluttony.media.MediaExtractor;
import com.gluttony.media.CdnSource;
import com.gluttony.media.MediaFiles;
import com.gluttony.media.MediaFiles.Attachment;
import com.gluttony.media.YtDlpRunner;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

import java.io.IOException;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.regex.Pattern;

import static com.gluttony.core.ExtractionException.Reason.*;

public final class InstagramExtractor extends MediaExtractor implements CdnSource {
    public interface Transport extends MediaFiles.Transport {}

    private static final ObjectMapper JSON = new ObjectMapper();
    private static final int PAGE_LIMIT = 8 * 1024 * 1024;
    private static final Pattern PATH = Pattern.compile("/(?:[A-Za-z0-9._]+/)?(p|reels?)/([A-Za-z0-9_-]{1,28})/?");
    private static final Pattern SCRIPT = Pattern.compile("(?is)<script\\b[^>]*>(.*?)</script>");
    private final Transport transport;
    private final Format output;

    public InstagramExtractor(YtDlpRunner runner, String ffmpeg, Transport transport, Format output) {
        super(runner, ffmpeg, "Instagram", "[A-Za-z0-9_-]{1,28}");
        this.transport = transport;
        this.output = output;
    }

    @Override
    public Format defaultFormat() { return output; }

    @Override
    public boolean supports(URI url) {
        if (!"https".equalsIgnoreCase(url.getScheme()) || url.getHost() == null ||
                url.getPort() != -1 || url.getRawUserInfo() != null) return false;
        String host = url.getHost().toLowerCase(Locale.ROOT);
        if (!List.of("instagram.com", "www.instagram.com", "m.instagram.com").contains(host)) return false;
        var match = PATH.matcher(url.getRawPath());
        return match.matches() && (match.group(1).equals("p") ? Format.ZIP : Format.MP4) == output;
    }

    @Override
    public Path extract(URI url, Path dir, Format format) throws IOException, InterruptedException {
        Media media;
        try {
            media = resolveMedia(url, format);
        } catch (ExtractionException failure) {
            if (output != Format.MP4 || failure.reason() != LOOKUP_FAILED) throw failure;
            return super.extract(page(url), dir, format);
        }
        return new MediaFiles(transport).download(media.files(), dir, output == Format.MP4);
    }

    private URI page(URI url) {
        var match = PATH.matcher(url.getRawPath());
        if (!match.matches()) throw new IllegalArgumentException("Invalid path");
        return URI.create("https://www.instagram.com/" + (output == Format.MP4 ? "reel/" : "p/") + match.group(2) + "/");
    }

    public Media resolveMedia(URI url, Format format) throws IOException {
        if (!supports(url) || format != null && !accepts(format)) throw new IllegalArgumentException("Invalid Instagram request");
        var match = PATH.matcher(url.getRawPath());
        if (!match.matches()) throw new IllegalArgumentException("Invalid path");
        String code = match.group(2);
        boolean reel = output == Format.MP4;
        URI page = page(url);
        JsonNode post = null;
        List<Attachment> items = null;
        StringBuilder diagnostic = new StringBuilder("stage=instagram");
        ExtractionException incomplete = null;
        for (String endpoint : reel ? List.of("") : List.of("", "embed/captioned/", "embed/")) {
            try {
                post = lookup(endpoint.isEmpty() ? page : page.resolve(endpoint), code);
                items = parse(post);
                break;
            } catch (IOException e) {
                if (e instanceof ExtractionException failure) {
                    if (failure.reason() == TOO_LARGE) throw failure;
                    if (failure.reason() == NO_MEDIA) incomplete = failure;
                }
                String label = endpoint.isEmpty() ? "page" : endpoint.contains("captioned") ? "captioned" : "embed";
                String message = String.valueOf(e.getMessage());
                diagnostic.append(" ").append(label).append("=")
                        .append(message.matches("HTTP [0-9]{3} from .*") ? message.substring(5, 8)
                                : e instanceof ExtractionException failure ? failure.reason() : e.getClass().getSimpleName());
            }
        }
        if (items == null) {
            if (!reel && incomplete != null) throw incomplete;
            throw new ExtractionException(LOOKUP_FAILED, null, diagnostic.toString());
        }
        if (items.stream().anyMatch(a -> !a.photo())) {
            String caption = post.path("caption").path("text").asString(
                    post.path("edge_media_to_caption").path("edges").path(0).path("node").path("text").asString(""));
            MediaLicense.requireForVideo(caption);
        }
        return new Media(items);
    }

    private JsonNode lookup(URI page, String code) throws IOException {
        try (var in = transport.open(page)) {
            byte[] data = in.readNBytes(PAGE_LIMIT + 1);
            if (data.length > PAGE_LIMIT) throw new ExtractionException(TOO_LARGE);
            String html = new String(data, StandardCharsets.UTF_8);
            var scripts = SCRIPT.matcher(html);
            while (scripts.find()) {
                String script = scripts.group(1).strip();
                if (!script.contains(code)) continue;
                // Public embeds wrap the JSON in ServerJS. Only read data, never execute the script.
                int handle = script.indexOf("s.handle({");
                if (handle >= 0) {
                    int end = script.indexOf("});requireLazy(", handle);
                    if (end < 0) end = script.lastIndexOf("});");
                    if (end > handle) script = script.substring(handle + "s.handle(".length(), end + 1);
                }
                if (script.startsWith("window.__additionalDataLoaded(") || script.startsWith("window._sharedData")) {
                    int start = script.indexOf('{'), end = script.lastIndexOf('}');
                    if (start >= 0 && end > start) script = script.substring(start, end + 1);
                }
                if (!script.startsWith("{") && !script.startsWith("[")) continue;
                try {
                    JsonNode result = find(JSON.readTree(script), code);
                    if (result != null) return result;
                } catch (tools.jackson.core.JacksonException ignored) {
                    // Inline JavaScript is not necessarily JSON.
                }
            }
            // og:image can be a square crop or a play-button poster, even for og:type=article.
            if (output == Format.ZIP && html.contains("data-media-type=\"GraphImage\"")
                    && html.contains("data-permalink=\"https://www.instagram.com/p/" + code + "/")) {
                var image = Pattern.compile("<img\\s+class=\"EmbeddedMediaImage\"[^>]{0,4096}?\\ssrc=\"([^\"]+)\"").matcher(html);
                if (image.find()) return JSON.createObjectNode().put("display_url", image.group(1).replace("&amp;", "&"));
            }
        }
        throw new ExtractionException(LOOKUP_FAILED);
    }

    private static JsonNode find(JsonNode node, String code) {
        if (code.equals(node.path("code").asString("")) || code.equals(node.path("shortcode").asString(""))) {
            if (node.path("if_not_gated_logged_out").isObject()) node = node.path("if_not_gated_logged_out");
            if (node.has("image_versions2") || node.has("display_url") || node.has("video_versions")
                    || node.has("video_url") || node.has("edge_sidecar_to_children") || node.has("carousel_media")) {
                return node;
            }
        }
        if (node.isString()) {
            String nested = node.asString().strip();
            if (nested.startsWith("{") && nested.contains(code) && nested.contains("shortcode_media")) {
                try {
                    JsonNode data = JSON.readTree(nested);
                    if (data.has("gql_data")) data = data.path("gql_data");
                    return find(data.path("shortcode_media"), code);
                } catch (tools.jackson.core.JacksonException ignored) {
                    return null;
                }
            }
        }
        if (node.isContainer()) {
            for (var child : node) {
                JsonNode found = find(child, code);
                if (found != null) return found;
            }
        }
        return null;
    }

    private static List<Attachment> parse(JsonNode post) throws ExtractionException {
        List<Attachment> items = new ArrayList<>();
        JsonNode edges = post.path("edge_sidecar_to_children");
        JsonNode children = post.path("carousel_media");
        int count = post.path("carousel_media_count").asInt(edges.path("count").asInt(-1));
        if (children.isArray()) {
            for (var child : children) items.add(attachment(child));
        } else if (edges.path("edges").isArray()) {
            for (var edge : edges.path("edges")) items.add(attachment(edge.path("node")));
        } else if (post.path("media_type").asInt(0) != 8 &&
                !post.path("__typename").asString("").endsWith("Sidecar")) {
            items.add(attachment(post));
        }
        if (items.isEmpty() || (count > 0 && count != items.size())) throw new ExtractionException(NO_MEDIA);
        if (items.size() > 20) throw new ExtractionException(TOO_LARGE);
        return items;
    }

    private static Attachment attachment(JsonNode item) throws ExtractionException {
        boolean video = item.path("__typename").asString("").endsWith("Video") || item.path("is_video").asBoolean(false) || item.path("media_type").asInt(0) == 2
                || item.path("video_versions").size() > 0 || item.path("video_url").isString();
        JsonNode versions = video ? item.path("video_versions") : item.path("image_versions2").path("candidates");
        String src = item.path(video ? "video_url" : "display_url").asString("");
        long best = -1;
        for (var version : versions) {
            long area = version.path("width").asLong(0) * version.path("height").asLong(0);
            if (area > best && version.path("url").isString()) {
                src = version.path("url").asString();
                best = area;
            }
        }
        if (src.isBlank()) throw new ExtractionException(NO_MEDIA);
        URI uri;
        try {
            uri = URI.create(src);
        } catch (IllegalArgumentException e) {
            throw new ExtractionException(LOOKUP_FAILED, e);
        }
        String host = uri.getHost() == null ? "" : uri.getHost().toLowerCase(Locale.ROOT);
        if (!"https".equals(uri.getScheme()) || uri.getRawUserInfo() != null || uri.getPort() != -1 ||
                !(host.endsWith(".cdninstagram.com") || host.endsWith(".fbcdn.net"))) {
            throw new ExtractionException(LOOKUP_FAILED);
        }
        return new Attachment(uri, !video);
    }
}
