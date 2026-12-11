package com.waker.storage.channel;

import com.fasterxml.jackson.core.type.TypeReference;
import com.waker.common.json.JsonUtils;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.security.GeneralSecurityException;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.security.SecureRandom;
import java.util.Base64;
import java.util.LinkedHashMap;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import javax.crypto.Cipher;
import javax.crypto.spec.GCMParameterSpec;
import javax.crypto.spec.SecretKeySpec;

/**
 * Provides AES-256-GCM field-level encryption and redaction helpers for sensitive IM channel runtime credentials
 * (such as {@code client_secret}, {@code bot_token}, and {@code context_token}).
 */
public final class ChannelSecretCrypto {

    public static final String ENCRYPTED_PREFIX = "enc:v1:";
    public static final String MASKED_VALUE = "********";

    private static final String AES_GCM_TRANSFORMATION = "AES/GCM/NoPadding";
    private static final int GCM_IV_LENGTH_BYTES = 12;
    private static final int GCM_TAG_LENGTH_BITS = 128;
    private static final SecureRandom SECURE_RANDOM = new SecureRandom();
    private static final TypeReference<Map<String, Object>> MAP_TYPE = new TypeReference<>() {};

    private static final Set<String> SENSITIVE_KEYS = Set.of(
            "client_secret",
            "bot_token",
            "context_token",
            "app_secret",
            "secret",
            "access_token",
            "refresh_token",
            "webhook_secret");

    private final SecretKeySpec secretKey;

    private ChannelSecretCrypto(SecretKeySpec secretKey) {
        this.secretKey = secretKey;
    }

    public static ChannelSecretCrypto noop() {
        return new ChannelSecretCrypto(null);
    }

    public static ChannelSecretCrypto withKey(String passphrase) {
        if (passphrase == null || passphrase.isBlank()) {
            return noop();
        }
        return new ChannelSecretCrypto(deriveAes256Key(passphrase));
    }

    public boolean isEncryptionEnabled() {
        return secretKey != null;
    }

    public static boolean isSensitiveKey(String key) {
        if (key == null || key.isBlank()) {
            return false;
        }
        return SENSITIVE_KEYS.contains(key.trim().toLowerCase(Locale.ROOT));
    }

    public String encryptValue(String plaintext) {
        if (plaintext == null || plaintext.isEmpty() || secretKey == null || plaintext.startsWith(ENCRYPTED_PREFIX)) {
            return plaintext;
        }
        try {
            byte[] iv = new byte[GCM_IV_LENGTH_BYTES];
            SECURE_RANDOM.nextBytes(iv);
            Cipher cipher = Cipher.getInstance(AES_GCM_TRANSFORMATION);
            cipher.init(Cipher.ENCRYPT_MODE, secretKey, new GCMParameterSpec(GCM_TAG_LENGTH_BITS, iv));
            byte[] cipherBytes = cipher.doFinal(plaintext.getBytes(StandardCharsets.UTF_8));
            ByteBuffer combined = ByteBuffer.allocate(iv.length + cipherBytes.length);
            combined.put(iv);
            combined.put(cipherBytes);
            return ENCRYPTED_PREFIX + Base64.getEncoder().encodeToString(combined.array());
        } catch (GeneralSecurityException ex) {
            throw new IllegalStateException("Failed to encrypt channel secret", ex);
        }
    }

    public String decryptValue(String value) {
        if (value == null || !value.startsWith(ENCRYPTED_PREFIX)) {
            return value;
        }
        if (secretKey == null) {
            throw new IllegalStateException("Encrypted channel secret encountered without configured decryption key");
        }
        try {
            byte[] decoded = Base64.getDecoder().decode(value.substring(ENCRYPTED_PREFIX.length()));
            if (decoded.length <= GCM_IV_LENGTH_BYTES) {
                throw new IllegalArgumentException("Malformed encrypted channel secret payload");
            }
            byte[] iv = new byte[GCM_IV_LENGTH_BYTES];
            byte[] cipherBytes = new byte[decoded.length - GCM_IV_LENGTH_BYTES];
            System.arraycopy(decoded, 0, iv, 0, GCM_IV_LENGTH_BYTES);
            System.arraycopy(decoded, GCM_IV_LENGTH_BYTES, cipherBytes, 0, cipherBytes.length);
            Cipher cipher = Cipher.getInstance(AES_GCM_TRANSFORMATION);
            cipher.init(Cipher.DECRYPT_MODE, secretKey, new GCMParameterSpec(GCM_TAG_LENGTH_BITS, iv));
            byte[] plainBytes = cipher.doFinal(cipherBytes);
            return new String(plainBytes, StandardCharsets.UTF_8);
        } catch (GeneralSecurityException ex) {
            throw new IllegalStateException("Failed to decrypt channel secret", ex);
        }
    }

    public String encryptSensitiveJson(String configJson) {
        if (!isEncryptionEnabled() || configJson == null || configJson.isBlank() || "{}".equals(configJson.trim())) {
            return configJson == null ? "{}" : configJson;
        }
        Map<String, Object> parsed = parseMapSafely(configJson);
        if (parsed == null) {
            return configJson;
        }
        boolean modified = false;
        Map<String, Object> next = new LinkedHashMap<>(parsed.size());
        for (Map.Entry<String, Object> entry : parsed.entrySet()) {
            Object val = entry.getValue();
            if (isSensitiveKey(entry.getKey()) && val instanceof String str && !str.isBlank()) {
                next.put(entry.getKey(), encryptValue(str));
                modified = true;
            } else {
                next.put(entry.getKey(), val);
            }
        }
        return modified ? JsonUtils.toJson(next) : configJson;
    }

    public String decryptSensitiveJson(String configJson) {
        if (configJson == null || configJson.isBlank() || "{}".equals(configJson.trim())) {
            return configJson == null ? "{}" : configJson;
        }
        Map<String, Object> parsed = parseMapSafely(configJson);
        if (parsed == null) {
            return configJson;
        }
        boolean modified = false;
        Map<String, Object> next = new LinkedHashMap<>(parsed.size());
        for (Map.Entry<String, Object> entry : parsed.entrySet()) {
            Object val = entry.getValue();
            if (isSensitiveKey(entry.getKey()) && val instanceof String str && str.startsWith(ENCRYPTED_PREFIX)) {
                next.put(entry.getKey(), decryptValue(str));
                modified = true;
            } else {
                next.put(entry.getKey(), val);
            }
        }
        return modified ? JsonUtils.toJson(next) : configJson;
    }

    public static Map<String, Object> maskSensitiveMap(Map<String, Object> raw) {
        if (raw == null || raw.isEmpty()) {
            return Map.of();
        }
        Map<String, Object> masked = new LinkedHashMap<>(raw.size());
        for (Map.Entry<String, Object> entry : raw.entrySet()) {
            Object val = entry.getValue();
            if (isSensitiveKey(entry.getKey()) && val != null && !val.toString().isBlank()) {
                masked.put(entry.getKey(), MASKED_VALUE);
            } else {
                masked.put(entry.getKey(), val);
            }
        }
        return masked;
    }

    public static String maskSensitiveJson(String configJson) {
        if (configJson == null || configJson.isBlank()) {
            return "{}";
        }
        Map<String, Object> parsed = parseMapSafely(configJson);
        if (parsed == null) {
            return "{}";
        }
        return JsonUtils.toJson(maskSensitiveMap(parsed));
    }

    private static Map<String, Object> parseMapSafely(String json) {
        try {
            return JsonUtils.fromJson(json, MAP_TYPE);
        } catch (Exception ex) {
            return null;
        }
    }

    private static SecretKeySpec deriveAes256Key(String passphrase) {
        try {
            MessageDigest sha256 = MessageDigest.getInstance("SHA-256");
            byte[] keyBytes = sha256.digest(passphrase.getBytes(StandardCharsets.UTF_8));
            return new SecretKeySpec(keyBytes, "AES");
        } catch (NoSuchAlgorithmException ex) {
            throw new IllegalStateException("SHA-256 algorithm unavailable", ex);
        }
    }
}
