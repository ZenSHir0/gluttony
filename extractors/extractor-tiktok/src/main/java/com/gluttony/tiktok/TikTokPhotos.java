package com.gluttony.tiktok;

import com.gluttony.core.ExtractionException;
import com.gluttony.media.MediaFiles;
import com.gluttony.media.MediaFiles.Attachment;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

import java.io.IOException;
import java.net.HttpURLConnection;
import java.net.SocketTimeoutException;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.regex.Pattern;

import static com.gluttony.core.ExtractionException.Reason.*;

public record TikTokPhotos(MediaFiles.Transport transport, Redirect redirects) {
    private static final ObjectMapper JSON = new ObjectMapper();
    private static final int PAGE_LIMIT = 8 * 1024 * 1024;
    private static final Pattern SCRIPT = Pattern.compile(
            "(?is)<script\\b[^>]*\\bid\\s*=\\s*['\"](__UNIVERSAL_DATA_FOR_REHYDRATION__|SIGI_STATE)['\"][^>]*>(.*?)</script>");
    private static final List<String> CDN = List.of(".tiktokcdn.com", ".tiktokcdn-us.com",
            ".tiktokcdn-eu.com", ".tiktokcdn-in.com", ".tiktokcdn-eu.net", ".tiktok.com", ".byteimg.com");

    @FunctionalInterface
    public interface Redirect {
        URI next(URI url) throws IOException;
    }

    public static URI redirect(URI url) throws IOException {
        var connection = (HttpURLConnection) url.toURL().openConnection();
        connection.setInstanceFollowRedirects(false);
        connection.setConnectTimeout(10_000);
        connection.setReadTimeout(15_000);
        try {
            int status = connection.getResponseCode();
            String location = connection.getHeaderField("Location");
            if (status < 300 || status >= 400 || location == null) throw new IOException("Missing TikTok redirect");
            return url.resolve(location);
        } finally {
            connection.disconnect();
        }
    }

    URI expand(URI url) throws ExtractionException {
        try {
            return redirects.next(url);
        } catch (IOException | IllegalArgumentException e) {
            throw new ExtractionException(e instanceof SocketTimeoutException ? TIMEOUT : LOOKUP_FAILED, e);
        }
    }

    Path archive(List<Attachment> images, Path dir) throws IOException, InterruptedException {
        return new MediaFiles(transport).download(images, dir, false);
    }

    List<Attachment> lookup(URI url, String id) throws ExtractionException {
        String path = url.getRawPath().replaceFirst("/$", "");
        URI page = URI.create("https://www.tiktok.com" + path.replace("/photo/", "/video/"));
        JsonNode item;
        try {
            item = readPost(page, id);
        } catch (IOException e) {
            if (e instanceof ExtractionException failure && failure.reason() != LOOKUP_FAILED) throw failure;
            if (!path.contains("/photo/")) throw lookupFailure(e);
            try {
                item = readPost(URI.create("https://www.tiktok.com" + path), id);
            } catch (IOException second) {
                second.addSuppressed(e);
                throw lookupFailure(second);
            }
        }
        JsonNode post = item.path("imagePost");
        if (post.isMissingNode() || post.isNull()) return List.of();
        JsonNode images = post.path("images");
        if (!images.isArray() || images.isEmpty() || post.path("imageCount").asInt(images.size()) != images.size()) {
            throw new ExtractionException(NO_MEDIA);
        }
        if (images.size() > 35) throw new ExtractionException(TOO_LARGE);
        List<Attachment> result = new ArrayList<>();
        for (JsonNode image : images) result.add(new Attachment(imageUrl(image), true));
        return result;
    }

    private static ExtractionException lookupFailure(IOException e) {
        if (e instanceof ExtractionException failure) return failure;
        return new ExtractionException(e instanceof SocketTimeoutException ? TIMEOUT : LOOKUP_FAILED, e);
    }

    private JsonNode readPost(URI page, String id) throws IOException {
        try (var in = transport.open(page)) {
            byte[] data = in.readNBytes(PAGE_LIMIT + 1);
            if (data.length > PAGE_LIMIT) throw new ExtractionException(TOO_LARGE);
            var script = SCRIPT.matcher(new String(data, StandardCharsets.UTF_8));
            while (script.find()) {
                try {
                    JsonNode root = JSON.readTree(script.group(2));
                    JsonNode detail = root.path("__DEFAULT_SCOPE__").path("webapp.video-detail");
                    if (detail.path("statusMsg").asString("").contains("cross_border_block")) {
                        throw new ExtractionException(REGION_BLOCKED);
                    }
                    JsonNode item = script.group(1).equals("SIGI_STATE")
                            ? root.path("ItemModule").path(id)
                            : detail.path("itemInfo").path("itemStruct");
                    if (id.equals(item.path("id").asString(""))) return item;
                } catch (tools.jackson.core.JacksonException ignored) {
                    // A second metadata block may still contain the requested post.
                }
            }
        }
        throw new ExtractionException(LOOKUP_FAILED);
    }

    private static URI imageUrl(JsonNode image) throws ExtractionException {
        for (String field : List.of("imageURL", "displayImage")) {
            for (JsonNode entry : image.path(field).path("urlList")) {
                try {
                    URI uri = URI.create(entry.asString(""));
                    if (!"https".equals(uri.getScheme()) || uri.getRawUserInfo() != null
                            || uri.getPort() != -1 || uri.getHost() == null) continue;
                    String host = uri.getHost().toLowerCase(Locale.ROOT);
                    if (CDN.stream().anyMatch(host::endsWith)) return uri;
                } catch (IllegalArgumentException ignored) {
                    // Try another CDN address for the same slide.
                }
            }
        }
        throw new ExtractionException(LOOKUP_FAILED);
    }
}
