package com.intellitransfer.transfer;

import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.time.format.DateTimeFormatter;
import java.util.Locale;
import java.util.UUID;
import java.util.regex.Pattern;

final class DestinationFilename {
    private static final Pattern PART = Pattern.compile("\\{(filename|basename|date|timestamp|id)\\}|[A-Za-z0-9._-]+");
    private static final DateTimeFormatter DATE = DateTimeFormatter.ofPattern("uuuuMMdd", Locale.ROOT);
    private static final DateTimeFormatter TIMESTAMP = DateTimeFormatter.ofPattern("uuuuMMdd'T'HHmmssSSS'Z'", Locale.ROOT);
    private static final UUID EXAMPLE_ID = new UUID(0, 0);

    private DestinationFilename() {}

    static String normalize(String pattern) {
        return pattern == null || pattern.isBlank() ? null : pattern.strip();
    }

    static void validate(String pattern, boolean encrypted) {
        if (pattern == null) return;
        if (pattern.length() > 240) throw new IllegalArgumentException("Use a filename pattern of at most 240 characters.");
        render(pattern, "a".repeat(180), EXAMPLE_ID, OffsetDateTime.now(ZoneOffset.UTC), encrypted);
    }

    static String render(String pattern, String filename, UUID delivery, OffsetDateTime acceptedAt, boolean encrypted) {
        String suffix = encrypted ? ".pgp" : "";
        if (pattern == null) return delivery + "-" + filename + suffix;
        int lastDot = filename.lastIndexOf('.');
        String basename = lastDot < 0 ? filename : filename.substring(0, lastDot);
        var utc = acceptedAt.withOffsetSameInstant(ZoneOffset.UTC);
        var parts = PART.matcher(pattern);
        var result = new StringBuilder();
        int parsed = 0;
        while (parts.find() && parts.start() == parsed) {
            String token = parts.group(1);
            result.append(token == null ? parts.group() : switch (token) {
                case "filename" -> filename;
                case "basename" -> basename;
                case "date" -> DATE.format(utc);
                case "timestamp" -> TIMESTAMP.format(utc);
                case "id" -> delivery.toString();
                default -> throw new IllegalStateException("Unexpected filename token.");
            });
            parsed = parts.end();
        }
        if (parsed != pattern.length()) {
            throw new IllegalArgumentException("Use filename tokens {filename}, {basename}, {date}, {timestamp} or {id} and plain filename characters.");
        }
        String name = result.append(suffix).toString();
        try {
            Connectors.requireFilename(name);
        } catch (IllegalArgumentException error) {
            throw new IllegalArgumentException("The resulting filename must start with a letter or digit, be at most 240 characters, and contain no paths or consecutive dots.");
        }
        return name;
    }
}
