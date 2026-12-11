package com.waker.server.auth;

import org.springframework.boot.context.properties.ConfigurationProperties;

/**
 * Strongly typed authentication, JWT, PAT, and brute-force throttling settings.
 */
@ConfigurationProperties(prefix = "waker.auth")
public record AuthProperties(
        Boolean enabled,
        String jwtSecret,
        long tokenTtlSeconds,
        int maxFailedAttempts,
        long lockWindowSeconds,
        boolean allowRegistration,
        String patPrefix) {

    public static final String DEFAULT_DEV_JWT_SECRET = "dev-only-change-me-in-env-file-32bytes-minimum";
    public static final String DEFAULT_PAT_PREFIX = "wkp_";

    public AuthProperties {
        if (enabled == null) {
            enabled = Boolean.TRUE;
        }
        if (jwtSecret == null || jwtSecret.length() < 32) {
            jwtSecret = DEFAULT_DEV_JWT_SECRET;
        }
        if (tokenTtlSeconds <= 0) {
            tokenTtlSeconds = 604800L;
        }
        if (maxFailedAttempts <= 0) {
            maxFailedAttempts = 5;
        }
        if (lockWindowSeconds <= 0) {
            lockWindowSeconds = 300L;
        }
        if (patPrefix == null || patPrefix.isBlank()) {
            patPrefix = DEFAULT_PAT_PREFIX;
        }
    }

    public boolean isEnabled() {
        return Boolean.TRUE.equals(enabled);
    }

    public static AuthProperties defaults() {
        return new AuthProperties(true, DEFAULT_DEV_JWT_SECRET, 604800L, 5, 300L, false, DEFAULT_PAT_PREFIX);
    }
}
