package com.gluttony.media;

import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.util.Locale;
import java.util.regex.Pattern;

/** Keep only a bounded tail in memory. Never include remote text or command arguments in logs. */
final class YtDlpDiagnostics {
    private static final Pattern HTTP = Pattern.compile("\\bhttp(?: error| status(?: code)?)?[ :]+([45][0-9]{2})\\b");
    private final byte[] tail = new byte[8192];
    private int size;

    void drain(InputStream stream) {
        try (stream) {
            byte[] buffer = new byte[4096];
            for (int n; (n = stream.read(buffer)) != -1;) {
                int keep = Math.min(size, tail.length - n);
                System.arraycopy(tail, size - keep, tail, 0, keep);
                System.arraycopy(buffer, 0, tail, keep, n);
                size = keep + n;
            }
        } catch (IOException ignored) {
            // A terminated process can close its pipe before EOF.
        }
    }

    String reason() {
        if (size == 0) return "NO_STDERR";
        String error = new String(tail, 0, size, StandardCharsets.UTF_8).toLowerCase(Locale.ROOT);
        var http = HTTP.matcher(error);
        String status = null;
        while (http.find()) status = http.group(1);
        if (status != null) return "HTTP_" + status;
        if (error.contains("requested format is not available") || error.contains("no video formats"))
            return "FORMAT_UNAVAILABLE";
        if (error.contains("unable to parse") && error.contains("filter") || error.contains("invalid filter"))
            return "INVALID_FILTER";
        if (error.contains("unsupported url")) return "UNSUPPORTED_URL";
        if (error.contains("not available in your country") || error.contains("geo-restricted")) return "REGION_BLOCKED";
        if (error.contains("sign in") || error.contains("login required") || error.contains("registered users"))
            return "AUTH_REQUIRED";
        if (error.contains("name resolution") || error.contains("getaddrinfo") || error.contains("name or service not known"))
            return "DNS_FAILED";
        if (error.contains("timed out")) return "NETWORK_TIMEOUT";
        if (error.contains("connection refused")) return "CONNECTION_REFUSED";
        if (error.contains("connection reset")) return "CONNECTION_RESET";
        if (error.contains("certificate verify failed")) return "TLS_CERTIFICATE";
        if (error.contains("no space left")) return "DISK_FULL";
        if (error.contains("permission denied")) return "PERMISSION_DENIED";
        if (error.contains("ffmpeg")) return "FFMPEG_ERROR";
        if (error.contains("postprocessing")) return "POSTPROCESSING_FAILED";
        if (error.contains("unable to extract")) return "EXTRACTION_FAILED";
        if (error.contains("no such option")) return "INVALID_OPTION";
        if (error.contains("traceback")) return "PYTHON_EXCEPTION";
        return "UNCLASSIFIED";
    }
}
