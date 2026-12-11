package com.waker.storage.memory;

import java.time.Instant;

/**
 * Persistent long-term memory row from {@code memories} supporting global/agent-scoped and project-scoped memory.
 */
public record MemoryRecord(
        String id,
        String userId,
        String agentName,
        String projectId,
        String scope,
        String factText,
        double confidence,
        double correctionBoost,
        double halfLifeDays,
        Instant lastAccessedAt,
        String metadataJson,
        Instant createdAt,
        Instant updatedAt) {}
