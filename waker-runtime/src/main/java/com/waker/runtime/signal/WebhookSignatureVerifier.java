package com.waker.runtime.signal;

import com.fasterxml.jackson.databind.JsonNode;
import com.waker.common.error.ErrorCode;
import com.waker.common.error.WakerException;
import com.waker.common.json.JsonUtils;
import java.nio.charset.StandardCharsets;
import java.security.InvalidKeyException;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.HexFormat;
import java.util.Locale;
import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;

/**
 * Constant-time HMAC-SHA256 webhook signature validator supporting {@code X-Waker-Signature: sha256=<hex>}.
 */
public final class WebhookSignatureVerifier {

    public static final String SIGNATURE_HEADER = "X-Waker-Signature";
    private static final String HMAC_ALGORITHM = "HmacSHA256";
    private static final String SHA256_PREFIX = "sha256=";

    private WebhookSignatureVerifier() {}

    /**
     * Computes {@code sha256=<hex>} HMAC-SHA256 signature for the given payload and secret.
     */
    public static String sign(String secret, byte[] payload) {
        byte[] mac = computeHmac(secret, payload);
        return SHA256_PREFIX + HexFormat.of().formatHex(mac);
    }

    /**
     * Verifies signature in constant time. If {@code secret} is null or blank, verification succeeds.
     * When {@code secret} is configured, throws {@link WakerException} ({@link ErrorCode#UNAUTHORIZED})
     * if signature is missing, malformed, or does not match.
     */
    public static void verifyOrThrow(String secret, byte[] payload, String signatureHeader) {
        if (secret == null || secret.isBlank()) {
            return;
        }
        if (!verify(secret, payload, signatureHeader)) {
            throw new WakerException(ErrorCode.UNAUTHORIZED, "Invalid or missing webhook HMAC signature");
        }
    }

    public static boolean verify(String secret, byte[] payload, String signatureHeader) {
        if (secret == null || secret.isBlank()) {
            return true;
        }
        if (signatureHeader == null || signatureHeader.isBlank()) {
            return false;
        }
        String trimmed = signatureHeader.trim();
        String hex = trimmed.regionMatches(true, 0, SHA256_PREFIX, 0, SHA256_PREFIX.length())
                ? trimmed.substring(SHA256_PREFIX.length()).trim()
                : trimmed;
        if (hex.length() != 64) {
            return false;
        }
        byte[] provided;
        try {
            provided = HexFormat.of().parseHex(hex.toLowerCase(Locale.ROOT));
        } catch (IllegalArgumentException ex) {
            return false;
        }
        byte[] expected = computeHmac(secret, payload);
        return MessageDigest.isEqual(expected, provided);
    }

    public static String extractSecretFromConfig(String configJson) {
        if (configJson == null || configJson.isBlank() || "{}".equals(configJson)) {
            return null;
        }
        try {
            JsonNode root = JsonUtils.readTree(configJson);
            JsonNode secretNode = root.get("secret");
            if (secretNode != null && secretNode.isTextual()) {
                String secret = secretNode.asText().trim();
                return secret.isEmpty() ? null : secret;
            }
        } catch (Exception ignored) {
            // malformed configJson treated as no secret configured
        }
        return null;
    }

    private static byte[] computeHmac(String secret, byte[] payload) {
        try {
            Mac mac = Mac.getInstance(HMAC_ALGORITHM);
            mac.init(new SecretKeySpec(secret.getBytes(StandardCharsets.UTF_8), HMAC_ALGORITHM));
            return mac.doFinal(payload == null ? new byte[0] : payload);
        } catch (NoSuchAlgorithmException | InvalidKeyException ex) {
            throw new IllegalStateException("Failed to compute HMAC-SHA256", ex);
        }
    }
}
