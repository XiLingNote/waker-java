package com.waker.storage.scheduler;

import java.time.Instant;
import java.util.List;
import java.util.Optional;

/**
 * Repository contract for persistent scheduled tasks ({@code scheduled_tasks}).
 */
public interface ScheduledTaskRepository {

    void create(ScheduledTaskRecord task);

    Optional<ScheduledTaskRecord> findById(String id);

    Optional<ScheduledTaskRecord> findByIdAndUser(String id, String userId);

    List<ScheduledTaskRecord> listByUser(String userId);

    List<ScheduledTaskRecord> findDueTasks(Instant now, int limit);

    int updateStatus(String id, String userId, String status, Instant nextRunAt);

    int updateTask(ScheduledTaskRecord task);

    int updateScheduleAfterRun(String id, String status, Instant lastRunAt, Instant nextRunAt);

    int updateScheduleAndConfigAfterRun(
            String id, String status, Instant lastRunAt, Instant nextRunAt, String notificationConfigJson);

    int deleteById(String id, String userId);
}
