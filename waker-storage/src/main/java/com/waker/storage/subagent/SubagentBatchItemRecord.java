package com.waker.storage.subagent;

import java.time.Instant;

/**
 * Persistent record mapped 1:1 to {@code subagent_batch_items}.
 */
public record SubagentBatchItemRecord(
        String id,
        String batchId,
        String itemKey,
        String roleName,
        String modelName,
        String prompt,
        String dependsOnJson,
        String status,
        String leaseOwner,
        Instant leaseExpiresAt,
        String resultSummary,
        String sourcesJson,
        String artifactsJson,
        String errorMessage,
        Instant startedAt,
        Instant finishedAt,
        Instant createdAt,
        Instant updatedAt) {}
