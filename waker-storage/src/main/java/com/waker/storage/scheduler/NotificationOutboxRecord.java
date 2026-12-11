package com.waker.storage.scheduler;

import java.time.Instant;

/**
 * Outbox entry from {@code notification_outbox} for decoupled notification delivery after scheduled
 * tasks or proactive digests.
 */
public record NotificationOutboxRecord(
        String id,
        String userId,
        String taskId,
        String channelType,
        String payloadJson,
        String status,
        int retryCount,
        String lastError,
        Instant createdAt,
        Instant updatedAt) {}
