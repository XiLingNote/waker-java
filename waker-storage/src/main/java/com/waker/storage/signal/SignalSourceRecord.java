package com.waker.storage.signal;

import java.time.Instant;

/**
 * Persistent signal source definition from {@code signal_sources}.
 */
public record SignalSourceRecord(
        String id,
        String userId,
        String projectId,
        String employeeId,
        String name,
        String sourceType,
        String endpointUrl,
        String configJson,
        String cronExpr,
        boolean enabled,
        Instant lastPolledAt,
        String lastFingerprint,
        Instant createdAt,
        Instant updatedAt) {}
