package com.gluttony.media;

import java.util.*;
import java.util.regex.Pattern;

public final class OpenGraph {
    private static final Pattern TAG = Pattern.compile("(?is)<meta\\b[^>]{1,16384}>");
    private static final Pattern ATTR = Pattern.compile("(?is)\\s(property|name|content)\\s*=\\s*(['\"])(.*?)\\2");

    private OpenGraph() {}

    public static Map<String, String> read(String html) {
        var fields = new HashMap<String, String>();
        var tags = TAG.matcher(html);
        while (tags.find()) {
            var attrs = ATTR.matcher(tags.group());
            String key = "", value = "";
            while (attrs.find()) {
                if (attrs.group(1).equalsIgnoreCase("content")) value = attrs.group(3);
                else if (attrs.group(3).startsWith("og:")) key = attrs.group(3);
            }
            if (!key.isEmpty() && !value.isBlank()) fields.putIfAbsent(key, value.replace("&amp;", "&")
                    .replace("&#x26;", "&").replace("&#38;", "&").replace("&#10;", "\n"));
        }
        return fields;
    }
}
