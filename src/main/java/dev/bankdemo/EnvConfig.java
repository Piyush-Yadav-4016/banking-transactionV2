package dev.bankdemo;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.Map;

/**
 * Loads configuration from a local {@code .env} file with OS environment variables taking precedence.
 */
public final class EnvConfig {
    private static final Path DEFAULT_PATH = Path.of(".env");

    private final Map<String, String> fileValues;

    EnvConfig(Map<String, String> fileValues) {
        this.fileValues = Collections.unmodifiableMap(new LinkedHashMap<>(fileValues));
    }

    public static EnvConfig load() {
        return load(DEFAULT_PATH);
    }

    public static EnvConfig load(Path path) {
        if (path == null || !Files.isRegularFile(path)) {
            return new EnvConfig(Map.of());
        }
        try {
            return new EnvConfig(parse(Files.readString(path, StandardCharsets.UTF_8)));
        } catch (IOException e) {
            throw new UncheckedIOException("Failed to read configuration file: " + path, e);
        }
    }

    static Map<String, String> parse(String content) {
        Map<String, String> values = new LinkedHashMap<>();
        for (String rawLine : content.split("\\R")) {
            String line = rawLine.strip();
            if (line.isEmpty() || line.startsWith("#")) continue;
            if (line.startsWith("export ")) line = line.substring(7).stripLeading();
            int separator = line.indexOf('=');
            if (separator <= 0) continue;
            String key = line.substring(0, separator).strip();
            String value = unquote(line.substring(separator + 1).strip());
            if (!key.isEmpty()) values.put(key, value);
        }
        return values;
    }

    private static String unquote(String raw) {
        if (raw.length() >= 2) {
            char first = raw.charAt(0);
            char last = raw.charAt(raw.length() - 1);
            if ((first == '"' && last == '"') || (first == '\'' && last == '\'')) {
                return raw.substring(1, raw.length() - 1);
            }
        }
        int inlineComment = raw.indexOf(" #");
        return inlineComment >= 0 ? raw.substring(0, inlineComment).stripTrailing() : raw;
    }

    public String get(String key) {
        String env = System.getenv(key);
        if (env != null && !env.isBlank()) return env;
        return fileValues.get(key);
    }

    public String getOrDefault(String key, String fallback) {
        String value = get(key);
        return value == null || value.isBlank() ? fallback : value;
    }

    public int getInt(String key, int fallback) {
        String value = get(key);
        if (value == null || value.isBlank()) return fallback;
        try {
            return Integer.parseInt(value.strip());
        } catch (NumberFormatException e) {
            throw new IllegalArgumentException("Configuration '" + key + "' must be an integer", e);
        }
    }

    public void applyLogLevel() {
        String level = get("BANK_LOG_LEVEL");
        if (level != null && !level.isBlank() && System.getProperty("BANK_LOG_LEVEL") == null) {
            System.setProperty("BANK_LOG_LEVEL", level.strip());
        }
    }
}
