package com.waker.storage.scheduler;

import java.time.Instant;

/**
 * Execution history row from {@code scheduled_task_runs}.
 */
public record ScheduledTaskRunRecord(
        String id,
        String taskId,
        String userId,
        String threadId,
        String triggerType,
        String status,
        String outputSummary,
        String errorMessage,
        boolean stopTriggered,
        Instant startedAt,
        Instant finishedAt,
        Instant createdAt,
        Instant updatedAt) {}
