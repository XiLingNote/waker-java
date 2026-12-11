package com.waker.runtime.signal;

/**
 * Outcome of {@link RelevanceGate#evaluateAndAct} for a deduplicated signal event.
 */
public record RelevanceGateResult(
        double score,
        String decision,
        String urgency,
        String reason,
        boolean budgetExceeded,
        String digestId,
        String sessionId) {}
