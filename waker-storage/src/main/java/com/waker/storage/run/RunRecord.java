package com.waker.storage.run;

import java.time.Instant;

/**
 * Persistent record corresponding to the V001 {@code runs} table.
 */
public record RunRecord(
        String runId,
        String threadId,
        String userId,
        String idempotencyKey,
        String status,
        String modelName,
        String inputJson,
        String outputJson,
        String errorCode,
        String errorMessage,
        String tokenUsageJson,
        Instant startedAt,
        Instant finishedAt,
        Instant createdAt,
        Instant updatedAt) {

    public Instant effectiveTimestamp() {
        if (startedAt != null) {
            return startedAt;
        }
        if (createdAt != null) {
            return createdAt;
        }
        return updatedAt;
    }

    public Long durationMillis() {
        if (startedAt == null || finishedAt == null) {
            return null;
        }
        long diff = finishedAt.toEpochMilli() - startedAt.toEpochMilli();
        return Math.max(0L, diff);
    }
}
