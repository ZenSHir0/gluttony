package com.gluttony.core;

import java.net.URI;
import java.util.List;

public final class ExtractorRegistry {
    private final List<Extractor> extractors;

    public ExtractorRegistry(List<Extractor> extractors) {
        this.extractors = List.copyOf(extractors);
    }

    public Extractor resolve(URI url) {
        if (url == null || !"https".equalsIgnoreCase(url.getScheme()) || url.getHost() == null
                || url.getRawUserInfo() != null || url.getPort() != -1) {
            throw new IllegalArgumentException("Expected an HTTPS link");
        }
        return extractors.stream().filter(extractor -> extractor.supports(url)).findFirst()
                .orElseThrow(() -> new IllegalArgumentException("Unsupported link"));
    }
}
