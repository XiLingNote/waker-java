package com.waker.storage.thread;

import java.time.Instant;

/**
 * Persistent thread metadata row from {@code threads_meta}.
 */
public record ThreadMetaRecord(
        String threadId,
        String userId,
        String projectId,
        String title,
        String agentName,
        String status,
        long messageSeq,
        String goalStateJson,
        String metadataJson,
        Instant deletedAt,
        Instant createdAt,
        Instant updatedAt) {}
