package com.waker.server.auth;

import com.fasterxml.jackson.core.type.TypeReference;
import com.waker.common.error.ErrorCode;
import com.waker.common.error.WakerException;
import com.waker.common.json.JsonUtils;
import java.nio.charset.StandardCharsets;
import java.security.GeneralSecurityException;
import java.security.MessageDigest;
import java.time.Instant;
import java.util.Base64;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Objects;
import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;
import org.springframework.stereotype.Component;

/**
 * Compact RFC 7519 HS256 JWT issuer and verifier carrying {@code token_version} for immediate revocation.
 */
@Component
public final class JwtTokenService {

    private static final String HEADER_B64 = Base64.getUrlEncoder()
            .withoutPadding()
            .encodeToString("{\"alg\":\"HS256\",\"typ\":\"JWT\"}".getBytes(StandardCharsets.UTF_8));
    private static final String HMAC_ALG = "HmacSHA256";
    private static final TypeReference<Map<String, Object>> MAP_TYPE = new TypeReference<>() {};

    private final AuthProperties properties;
    private final byte[] secretBytes;

    public JwtTokenService(AuthProperties properties) {
        this.properties = Objects.requireNonNull(properties, "properties must not be null");
        this.secretBytes = properties.jwtSecret().getBytes(StandardCharsets.UTF_8);
    }

    public String issue(String userId, String username, String role, int tokenVersion) {
        long now = Instant.now().getEpochSecond();
        long exp = now + properties.tokenTtlSeconds();

        Map<String, Object> claims = new LinkedHashMap<>();
        claims.put("sub", userId);
        claims.put("username", username);
        claims.put("role", role);
        claims.put("tv", tokenVersion);
        claims.put("iat", now);
        claims.put("exp", exp);

        String payloadB64 = Base64.getUrlEncoder()
                .withoutPadding()
                .encodeToString(JsonUtils.toJson(claims).getBytes(StandardCharsets.UTF_8));
        String signingInput = HEADER_B64 + "." + payloadB64;
        String signatureB64 = Base64.getUrlEncoder().withoutPadding().encodeToString(sign(signingInput));
        return signingInput + "." + signatureB64;
    }

    public JwtClaims verify(String token) {
        if (token == null || token.isBlank()) {
            throw new WakerException(ErrorCode.UNAUTHORIZED, "Missing access token");
        }
        String[] parts = token.split("\\.");
        if (parts.length != 3) {
            throw new WakerException(ErrorCode.UNAUTHORIZED, "Malformed access token");
        }
        String signingInput = parts[0] + "." + parts[1];
        byte[] expectedSig = sign(signingInput);
        byte[] providedSig;
        try {
            providedSig = Base64.getUrlDecoder().decode(parts[2]);
        } catch (IllegalArgumentException ex) {
            throw new WakerException(ErrorCode.UNAUTHORIZED, "Invalid token signature encoding");
        }
        if (!MessageDigest.isEqual(expectedSig, providedSig)) {
            throw new WakerException(ErrorCode.UNAUTHORIZED, "Invalid access token signature");
        }

        Map<String, Object> claims;
        try {
            String payloadJson = new String(Base64.getUrlDecoder().decode(parts[1]), StandardCharsets.UTF_8);
            claims = JsonUtils.fromJson(payloadJson, MAP_TYPE);
        } catch (Exception ex) {
            throw new WakerException(ErrorCode.UNAUTHORIZED, "Invalid access token payload");
        }

        long exp = asLong(claims.get("exp"));
        if (exp <= Instant.now().getEpochSecond()) {
            throw new WakerException(ErrorCode.UNAUTHORIZED, "Access token expired");
        }
        String sub = asString(claims.get("sub"));
        String username = asString(claims.get("username"));
        String role = asString(claims.get("role"));
        int tv = (int) asLong(claims.get("tv"));
        if (sub == null || sub.isBlank()) {
            throw new WakerException(ErrorCode.UNAUTHORIZED, "Invalid token subject");
        }
        return new JwtClaims(sub, username, role, tv, Instant.ofEpochSecond(exp));
    }

    private byte[] sign(String signingInput) {
        try {
            Mac mac = Mac.getInstance(HMAC_ALG);
            mac.init(new SecretKeySpec(secretBytes, HMAC_ALG));
            return mac.doFinal(signingInput.getBytes(StandardCharsets.UTF_8));
        } catch (GeneralSecurityException ex) {
            throw new WakerException(ErrorCode.INTERNAL_ERROR, "JWT signing failed", ex);
        }
    }

    private static String asString(Object value) {
        return value == null ? null : value.toString();
    }

    private static long asLong(Object value) {
        if (value instanceof Number num) {
            return num.longValue();
        }
        if (value instanceof String str) {
            try {
                return Long.parseLong(str);
            } catch (NumberFormatException ignored) {
                return 0L;
            }
        }
        return 0L;
    }

    public record JwtClaims(String userId, String username, String role, int tokenVersion, Instant expiresAt) {}
}
