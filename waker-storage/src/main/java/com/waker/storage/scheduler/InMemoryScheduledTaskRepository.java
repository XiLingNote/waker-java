package com.waker.storage.scheduler;

import com.waker.common.error.ErrorCode;
import com.waker.common.error.WakerException;
import java.time.Instant;
import java.util.Comparator;
import java.util.List;
import java.util.Objects;
import java.util.Optional;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.locks.ReentrantLock;

/**
 * Thread-safe in-memory fallback implementation of {@link ScheduledTaskRepository}.
 * Uses {@link ConcurrentHashMap} and {@link ReentrantLock} without {@code synchronized} for virtual-thread safety.
 */
public class InMemoryScheduledTaskRepository implements ScheduledTaskRepository {

    private final ConcurrentHashMap<String, ScheduledTaskRecord> store = new ConcurrentHashMap<>();
    private final ReentrantLock writeLock = new ReentrantLock();

    @Override
    public void create(ScheduledTaskRecord task) {
        Objects.requireNonNull(task, "task must not be null");
        Objects.requireNonNull(task.id(), "task.id must not be null");
        Objects.requireNonNull(task.userId(), "task.userId must not be null");

        writeLock.lock();
        try {
            if (store.containsKey(task.id())) {
                throw new WakerException(ErrorCode.CONFLICT, "Scheduled task already exists: " + task.id());
            }
            Instant now = task.createdAt() != null ? task.createdAt() : Instant.now();
            Instant updated = task.updatedAt() != null ? task.updatedAt() : now;
            ScheduledTaskRecord normalized = new ScheduledTaskRecord(
                    task.id(),
                    task.userId(),
                    task.threadId(),
                    task.name(),
                    (task.scheduleType() == null || task.scheduleType().isBlank()) ? "cron" : task.scheduleType(),
                    task.cronExpression() == null ? "" : task.cronExpression(),
                    task.runAt(),
                    (task.timezone() == null || task.timezone().isBlank()) ? "UTC" : task.timezone(),
                    task.prompt(),
                    task.stopCondition(),
                    (task.status() == null || task.status().isBlank()) ? "active" : task.status(),
                    task.lastRunAt(),
                    task.nextRunAt(),
                    task.notificationConfigJson() == null ? "{}" : task.notificationConfigJson(),
                    now,
                    updated);
            store.put(normalized.id(), normalized);
        } finally {
            writeLock.unlock();
        }
    }

    @Override
    public Optional<ScheduledTaskRecord> findById(String id) {
        if (id == null) {
            return Optional.empty();
        }
        return Optional.ofNullable(store.get(id));
    }

    @Override
    public Optional<ScheduledTaskRecord> findByIdAndUser(String id, String userId) {
        if (id == null || userId == null) {
            return Optional.empty();
        }
        ScheduledTaskRecord record = store.get(id);
        if (record == null || !Objects.equals(userId, record.userId())) {
            return Optional.empty();
        }
        return Optional.of(record);
    }

    @Override
    public List<ScheduledTaskRecord> listByUser(String userId) {
        if (userId == null) {
            return List.of();
        }
        return store.values().stream()
                .filter(t -> Objects.equals(userId, t.userId()))
                .sorted(Comparator.comparing(
                                ScheduledTaskRecord::createdAt, Comparator.nullsLast(Comparator.naturalOrder()))
                        .reversed())
                .toList();
    }

    @Override
    public List<ScheduledTaskRecord> findDueTasks(Instant now, int limit) {
        int safeLimit = Math.max(1, Math.min(limit, 200));
        Instant refTime = now == null ? Instant.now() : now;
        return store.values().stream()
                .filter(t -> "active".equals(t.status()))
                .filter(t -> t.nextRunAt() != null && !t.nextRunAt().isAfter(refTime))
                .sorted(Comparator.comparing(ScheduledTaskRecord::nextRunAt))
                .limit(safeLimit)
                .toList();
    }

    @Override
    public int updateStatus(String id, String userId, String status, Instant nextRunAt) {
        if (id == null || userId == null) {
            return 0;
        }
        writeLock.lock();
        try {
            ScheduledTaskRecord existing = store.get(id);
            if (existing == null || !Objects.equals(userId, existing.userId())) {
                return 0;
            }
            store.put(
                    id,
                    new ScheduledTaskRecord(
                            existing.id(),
                            existing.userId(),
                            existing.threadId(),
                            existing.name(),
                            existing.scheduleType(),
                            existing.cronExpression(),
                            existing.runAt(),
                            existing.timezone(),
                            existing.prompt(),
                            existing.stopCondition(),
                            status,
                            existing.lastRunAt(),
                            nextRunAt,
                            existing.notificationConfigJson(),
                            existing.createdAt(),
                            Instant.now()));
            return 1;
        } finally {
            writeLock.unlock();
        }
    }

    @Override
    public int updateTask(ScheduledTaskRecord task) {
        if (task == null || task.id() == null || task.userId() == null) {
            return 0;
        }
        writeLock.lock();
        try {
            ScheduledTaskRecord existing = store.get(task.id());
            if (existing == null || !Objects.equals(task.userId(), existing.userId())) {
                return 0;
            }
            store.put(
                    task.id(),
                    new ScheduledTaskRecord(
                            existing.id(),
                            existing.userId(),
                            task.threadId(),
                            task.name(),
                            (task.scheduleType() == null || task.scheduleType().isBlank())
                                    ? "cron"
                                    : task.scheduleType(),
                            task.cronExpression() == null ? "" : task.cronExpression(),
                            task.runAt(),
                            (task.timezone() == null || task.timezone().isBlank()) ? "UTC" : task.timezone(),
                            task.prompt(),
                            task.stopCondition(),
                            (task.status() == null || task.status().isBlank()) ? existing.status() : task.status(),
                            existing.lastRunAt(),
                            task.nextRunAt(),
                            task.notificationConfigJson() == null ? "{}" : task.notificationConfigJson(),
                            existing.createdAt(),
                            Instant.now()));
            return 1;
        } finally {
            writeLock.unlock();
        }
    }

    @Override
    public int updateScheduleAfterRun(String id, String status, Instant lastRunAt, Instant nextRunAt) {
        if (id == null) {
            return 0;
        }
        writeLock.lock();
        try {
            ScheduledTaskRecord existing = store.get(id);
            if (existing == null) {
                return 0;
            }
            store.put(
                    id,
                    new ScheduledTaskRecord(
                            existing.id(),
                            existing.userId(),
                            existing.threadId(),
                            existing.name(),
                            existing.scheduleType(),
                            existing.cronExpression(),
                            existing.runAt(),
                            existing.timezone(),
                            existing.prompt(),
                            existing.stopCondition(),
                            status,
                            lastRunAt,
                            nextRunAt,
                            existing.notificationConfigJson(),
                            existing.createdAt(),
                            Instant.now()));
            return 1;
        } finally {
            writeLock.unlock();
        }
    }

    @Override
    public int updateScheduleAndConfigAfterRun(
            String id, String status, Instant lastRunAt, Instant nextRunAt, String notificationConfigJson) {
        if (id == null) {
            return 0;
        }
        writeLock.lock();
        try {
            ScheduledTaskRecord existing = store.get(id);
            if (existing == null) {
                return 0;
            }
            store.put(
                    id,
                    new ScheduledTaskRecord(
                            existing.id(),
                            existing.userId(),
                            existing.threadId(),
                            existing.name(),
                            existing.scheduleType(),
                            existing.cronExpression(),
                            existing.runAt(),
                            existing.timezone(),
                            existing.prompt(),
                            existing.stopCondition(),
                            status,
                            lastRunAt,
                            nextRunAt,
                            notificationConfigJson == null ? "{}" : notificationConfigJson,
                            existing.createdAt(),
                            Instant.now()));
            return 1;
        } finally {
            writeLock.unlock();
        }
    }

    @Override
    public int deleteById(String id, String userId) {
        if (id == null || userId == null) {
            return 0;
        }
        writeLock.lock();
        try {
            ScheduledTaskRecord existing = store.get(id);
            if (existing == null || !Objects.equals(userId, existing.userId())) {
                return 0;
            }
            store.remove(id);
            return 1;
        } finally {
            writeLock.unlock();
        }
    }
}
