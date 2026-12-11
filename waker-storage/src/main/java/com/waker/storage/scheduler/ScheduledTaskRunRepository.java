package com.waker.storage.scheduler;

import java.util.List;
import java.util.Optional;

/**
 * Repository contract for scheduled task run history ({@code scheduled_task_runs}).
 */
public interface ScheduledTaskRunRepository {

    void create(ScheduledTaskRunRecord run);

    Optional<ScheduledTaskRunRecord> findById(String id);

    int markCompleted(String id, String outputSummary, boolean stopTriggered);

    int markFailed(String id, String errorMessage);

    List<ScheduledTaskRunRecord> listByTask(String taskId, int limit);
}
