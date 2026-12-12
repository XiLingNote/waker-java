package com.waker.storage.subagent;

import java.time.Instant;

/**
 * Persistent record mapped 1:1 to {@code subagent_batches}.
 */
public record SubagentBatchRecord(
        String id,
        String userId,
        String threadId,
        String runId,
        String status,
        String summaryText,
        String artifactsJson,
        String acceptanceJson,
        Instant createdAt,
        Instant updatedAt) {}
