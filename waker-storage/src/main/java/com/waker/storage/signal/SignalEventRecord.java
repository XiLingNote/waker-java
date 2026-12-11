package com.waker.storage.signal;

import java.time.Instant;

/**
 * Persistent deduplicated signal event row from {@code signal_events}.
 */
public record SignalEventRecord(
        String id,
        String sourceId,
        String contentHash,
        String title,
        String url,
        String payloadJson,
        Double relevanceScore,
        String gateDecision,
        String gateReason,
        String sessionId,
        String employeeId,
        Instant processedAt,
        Instant createdAt) {}
