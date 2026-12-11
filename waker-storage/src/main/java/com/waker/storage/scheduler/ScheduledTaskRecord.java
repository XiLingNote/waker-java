package com.waker.storage.scheduler;

import java.time.Instant;

/**
 * Persistent scheduled task definition from {@code scheduled_tasks}, supporting both recurring Cron
 * schedules and one-shot executions.
 */
public record ScheduledTaskRecord(
        String id,
        String userId,
        String threadId,
        String name,
        String scheduleType,
        String cronExpression,
        Instant runAt,
        String timezone,
        String prompt,
        String stopCondition,
        String status,
        Instant lastRunAt,
        Instant nextRunAt,
        String notificationConfigJson,
        Instant createdAt,
        Instant updatedAt) {}
