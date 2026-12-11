package com.waker.storage.project;

import java.time.Instant;

/**
 * Persistent project workspace row from {@code projects}.
 */
public record ProjectRecord(
        String id,
        String userId,
        String name,
        String description,
        String instructions,
        boolean archived,
        boolean memoryEnabled,
        String metadataJson,
        Instant createdAt,
        Instant updatedAt) {}
