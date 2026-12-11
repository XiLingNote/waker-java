package com.waker.runtime.signal;

import java.util.List;

/**
 * Aggregated metrics and created digest IDs produced by a single source poll or webhook ingestion.
 */
public record SignalIngestionResult(
        String sourceId,
        int fetchedCount,
        int newCount,
        int deduplicatedCount,
        int triggeredCount,
        int skippedCount,
        int budgetExceededCount,
        List<String> digestIds) {

    public SignalIngestionResult {
        digestIds = digestIds == null ? List.of() : List.copyOf(digestIds);
    }
}
