package com.waker.storage.share;

import java.time.Instant;

/**
 * Persistent record for a shared thread snapshot ({@code thread_shares}).
 */
public record ThreadShareRecord(
        String id,
        String shareToken,
        String threadId,
        String userId,
        String checkpointId,
        long seqNo,
        String snapshotJson,
        String artifactsJson,
        Instant expiresAt,
        Instant revokedAt,
        Instant createdAt,
        Instant updatedAt) {

    public boolean isActive(Instant now) {
        return revokedAt == null && expiresAt != null && expiresAt.isAfter(now);
    }
}
