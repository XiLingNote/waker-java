package com.waker.server.auth;

import com.waker.common.error.ErrorCode;
import com.waker.common.error.WakerException;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.security.SecureRandom;
import java.util.Base64;
import java.util.HexFormat;
import java.util.Objects;
import org.springframework.stereotype.Component;

/**
 * Generates Personal Access Tokens (default {@code wkp_*}) and computes SHA-256 digests for storage lookup.
 */
@Component
public final class PatTokenService {

    private final String patPrefix;
    private final SecureRandom secureRandom = new SecureRandom();

    public PatTokenService(AuthProperties properties) {
        Objects.requireNonNull(properties, "properties must not be null");
        this.patPrefix = properties.patPrefix();
    }

    public GeneratedPat generate() {
        byte[] randomBytes = new byte[32];
        secureRandom.nextBytes(randomBytes);
        String rawToken = patPrefix + Base64.getUrlEncoder().withoutPadding().encodeToString(randomBytes);
        String displayPrefix = rawToken.substring(0, Math.min(12, rawToken.length()));
        return new GeneratedPat(rawToken, displayPrefix, digest(rawToken));
    }

    public boolean isPatToken(String token) {
        return token != null && token.startsWith(patPrefix);
    }

    public String digest(String rawToken) {
        try {
            MessageDigest sha256 = MessageDigest.getInstance("SHA-256");
            byte[] hash = sha256.digest(rawToken.getBytes(StandardCharsets.UTF_8));
            return HexFormat.of().formatHex(hash);
        } catch (NoSuchAlgorithmException ex) {
            throw new WakerException(ErrorCode.INTERNAL_ERROR, "SHA-256 unavailable", ex);
        }
    }

    public record GeneratedPat(String plaintextToken, String tokenPrefix, String tokenDigest) {}
}
