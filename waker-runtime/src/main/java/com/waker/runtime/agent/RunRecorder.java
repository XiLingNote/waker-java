package com.waker.runtime.agent;

import java.time.Instant;

/**
 * Runtime callback for recording completed, interrupted, or failed agent runs along with
 * token usage accounting (either provider-reported or character-estimated).
 */
@FunctionalInterface
public interface RunRecorder {

    void recordRun(RecordedRun run);

    record RecordedRun(
            String runId,
            String threadId,
            String userId,
            String employeeId,
            String status,
            String modelName,
            long inputTokens,
            long outputTokens,
            long cachedTokens,
            long totalTokens,
            long lastContextTokens,
            int llmCalls,
            boolean estimated,
            Instant startedAt,
            Instant finishedAt,
            String errorCode,
            String errorMessage) {}
}
