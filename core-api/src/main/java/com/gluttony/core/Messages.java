package com.gluttony.core;

import java.io.*;
import java.nio.file.*;
import java.util.Properties;
import static java.nio.charset.StandardCharsets.UTF_8;

public final class Messages {
    private static final Properties TEXT = load();

    private Messages() {}

    private static Properties load() {
        var defaults = new Properties();
        try (var reader = new InputStreamReader(Messages.class.getResourceAsStream("/bot-messages.properties"), UTF_8)) {
            defaults.load(reader);
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
        var file = Path.of("/opt/gluttony/bot-messages.properties");
        if (Files.isRegularFile(file)) {
            var overrides = new Properties(defaults);
            try (var reader = Files.newBufferedReader(file, UTF_8)) {
                overrides.load(reader);
                return overrides;
            } catch (IOException | IllegalArgumentException e) {
                System.getLogger(Messages.class.getName()).log(System.Logger.Level.WARNING,
                        "Cannot read bot-messages.properties, using bundled defaults");
            }
        }
        return defaults;
    }

    public static String text(String key) {
        return TEXT.getProperty(key, TEXT.getProperty("error.default"));
    }

    public static boolean has(String key) {
        return TEXT.getProperty(key) != null;
    }
}
