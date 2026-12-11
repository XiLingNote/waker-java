package com.waker.storage.user;

import java.time.Instant;

/**
 * Persistent user account row from {@code users}.
 */
public record UserRecord(
        String id,
        String username,
        String email,
        String passwordHash,
        String role,
        boolean active,
        int tokenVersion,
        String preferencesJson,
        Instant createdAt,
        Instant updatedAt) {

    public boolean isAdmin() {
        return "admin".equalsIgnoreCase(role);
    }
}
