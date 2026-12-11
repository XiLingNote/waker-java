package com.waker.runtime.signal;

import com.waker.common.json.JsonUtils;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.time.Instant;
import java.util.HexFormat;
import java.util.Map;

/**
 * Normalized signal item extracted from RSS/Atom, Git APIs, Web Diff, or Webhook payloads.
 */
public record SignalItem(
        String title,
        String url,
        String content,
        String externalId,
        Instant publishedAt,
        Map<String, Object> metadata) {

    public SignalItem {
        title = title == null ? "" : title.trim();
        url = (url == null || url.isBlank()) ? null : url.trim();
        content = content == null ? "" : content.trim();
        externalId = (externalId == null || externalId.isBlank()) ? null : externalId.trim();
        metadata = metadata == null ? Map.of() : Map.copyOf(metadata);
    }

    /**
     * Computes a deterministic SHA-256 hex digest for zero-token content-hash deduplication.
     */
    public String computeContentHash() {
        String normTitle = normalizeText(title);
        String normUrl = normalizeText(url);
        String normContent = normalizeText(content);
        String basis;
        if (!normTitle.isEmpty() || normUrl != null && !normUrl.isEmpty() || !normContent.isEmpty()) {
            basis = normTitle + "\n" + (normUrl == null ? "" : normUrl) + "\n" + normContent;
        } else if (externalId != null) {
            basis = normalizeText(externalId);
        } else {
            basis = JsonUtils.toJson(metadata);
        }
        return sha256Hex(basis);
    }

    public static String sha256Hex(String input) {
        try {
            MessageDigest md = MessageDigest.getInstance("SHA-256");
            byte[] digest = md.digest((input == null ? "" : input).getBytes(StandardCharsets.UTF_8));
            return HexFormat.of().formatHex(digest);
        } catch (NoSuchAlgorithmException ex) {
            throw new IllegalStateException("SHA-256 algorithm unavailable", ex);
        }
    }

    private static String normalizeText(String raw) {
        if (raw == null) {
            return "";
        }
        return raw.replace("\r\n", "\n")
                .replace('\r', '\n')
                .replaceAll("[ \\t\\f\\u00A0]+", " ")
                .replaceAll("\\n+", "\n")
                .trim();
    }
}
