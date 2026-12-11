package com.waker.storage.signal;

import java.time.Instant;

/**
 * Persistent proactive digest briefing row from {@code proactive_digests}.
 */
public record ProactiveDigestRecord(
        String id,
        String userId,
        String projectId,
        String employeeId,
        String eventId,
        String sessionId,
        String title,
        String summaryMarkdown,
        String urgency,
        String deliveryChannel,
        String deliveryStatus,
        Instant deliveredAt,
        Instant createdAt,
        Instant updatedAt) {}
