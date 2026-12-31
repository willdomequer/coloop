package com.coloop.common;

import java.security.MessageDigest;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.time.format.DateTimeFormatter;
import java.util.HexFormat;
import java.util.UUID;

/** Small string / time helpers shared across domains. */
public final class Texts {
    private static final DateTimeFormatter ISO_MILLIS = DateTimeFormatter.ofPattern("yyyy-MM-dd'T'HH:mm:ss.SSSXXX");

    private Texts() {
    }

    /** UTC ISO timestamp with milliseconds (the format stored in every table). */
    public static String nowIso() {
        return OffsetDateTime.now(ZoneOffset.UTC).format(ISO_MILLIS);
    }

    public static String newId() {
        return UUID.randomUUID().toString().replace("-", "");
    }

    public static String shortId(int length) {
        return newId().substring(0, length);
    }

    public static String truncate(String text, int limit) {
        if (text == null) {
            return "";
        }
        return text.length() <= limit ? text : text.substring(0, limit);
    }

    /** One-line title, ellipsized. */
    public static String title(String text, int limit) {
        String oneLine = String.join(" ", text.trim().split("\\s+"));
        return oneLine.length() <= limit ? oneLine : oneLine.substring(0, limit - 1) + "…";
    }

    public static String sha256Short(String text) {
        try {
            byte[] d = MessageDigest.getInstance("SHA-256").digest(text.getBytes(java.nio.charset.StandardCharsets.UTF_8));
            return HexFormat.of().formatHex(d).substring(0, 16);
        } catch (java.security.NoSuchAlgorithmException e) {
            throw new IllegalStateException(e);
        }
    }

    public static boolean isBlank(String s) {
        return s == null || s.isBlank();
    }
}
