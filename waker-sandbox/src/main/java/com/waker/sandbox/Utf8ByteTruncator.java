package com.waker.sandbox;

import java.nio.charset.StandardCharsets;

/**
 * Truncates byte buffers or strings to a maximum UTF-8 byte budget without splitting multi-byte codepoints.
 */
public final class Utf8ByteTruncator {

    public static final String TRUNCATION_NOTICE = "\n... [output truncated]";

    private Utf8ByteTruncator() {}

    public record TruncationResult(String text, boolean truncated, int originalBytes) {}

    public static TruncationResult truncate(byte[] rawBytes, int maxBytes) {
        if (rawBytes == null || rawBytes.length == 0) {
            return new TruncationResult("", false, 0);
        }
        if (maxBytes <= 0) {
            return new TruncationResult("", true, rawBytes.length);
        }
        if (rawBytes.length <= maxBytes) {
            return new TruncationResult(new String(rawBytes, StandardCharsets.UTF_8), false, rawBytes.length);
        }

        int safeEnd = findUtf8Boundary(rawBytes, maxBytes);
        String prefix = new String(rawBytes, 0, safeEnd, StandardCharsets.UTF_8);
        return new TruncationResult(prefix + TRUNCATION_NOTICE, true, rawBytes.length);
    }

    public static TruncationResult truncate(String input, int maxBytes) {
        if (input == null || input.isEmpty()) {
            return new TruncationResult("", false, 0);
        }
        return truncate(input.getBytes(StandardCharsets.UTF_8), maxBytes);
    }

    private static int findUtf8Boundary(byte[] bytes, int limit) {
        int end = Math.min(limit, bytes.length);
        if (end == 0 || end == bytes.length) {
            return end;
        }
        // If byte at `end` is a continuation byte (10xxxxxx), walk back to the start of that codepoint.
        if ((bytes[end] & 0xC0) == 0x80) {
            int pos = end - 1;
            while (pos > 0 && (bytes[pos] & 0xC0) == 0x80) {
                pos--;
            }
            return pos;
        }
        return end;
    }
}
