package com.waker.storage.user;

import java.time.Instant;

/**
 * Persistent Personal Access Token row from {@code pats}. Only stores the token digest, never the plaintext.
 */
public record PatRecord(
        String id,
        String userId,
        String name,
        String tokenPrefix,
        String tokenDigest,
        String scopesJson,
        Instant lastUsedAt,
        Instant expiresAt,
        Instant revokedAt,
        Instant createdAt,
        Instant updatedAt) {

    public boolean isRevoked() {
        return revokedAt != null;
    }

    public boolean isExpired(Instant now) {
        return expiresAt != null && expiresAt.isBefore(now);
    }
}
