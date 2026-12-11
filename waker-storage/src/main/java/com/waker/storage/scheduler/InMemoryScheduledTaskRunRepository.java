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
 * Thread-safe in-memory fallback implementation of {@link ScheduledTaskRunRepository}.
 * Uses {@link ConcurrentHashMap} and {@link ReentrantLock} without {@code synchronized} for virtual-thread safety.
 */
public class InMemoryScheduledTaskRunRepository implements ScheduledTaskRunRepository {

    private final ConcurrentHashMap<String, ScheduledTaskRunRecord> store = new ConcurrentHashMap<>();
    private final ReentrantLock writeLock = new ReentrantLock();

    @Override
    public void create(ScheduledTaskRunRecord run) {
        Objects.requireNonNull(run, "run must not be null");
        Objects.requireNonNull(run.id(), "run.id must not be null");
        Objects.requireNonNull(run.taskId(), "run.taskId must not be null");

        writeLock.lock();
        try {
            if (store.containsKey(run.id())) {
                throw new WakerException(ErrorCode.CONFLICT, "Scheduled task run already exists: " + run.id());
            }
            Instant now = run.createdAt() != null ? run.createdAt() : Instant.now();
            Instant started = run.startedAt() != null ? run.startedAt() : now;
            Instant updated = run.updatedAt() != null ? run.updatedAt() : now;
            ScheduledTaskRunRecord normalized = new ScheduledTaskRunRecord(
                    run.id(),
                    run.taskId(),
                    run.userId(),
                    run.threadId(),
                    (run.triggerType() == null || run.triggerType().isBlank()) ? "cron" : run.triggerType(),
                    (run.status() == null || run.status().isBlank()) ? "running" : run.status(),
                    run.outputSummary() == null ? "" : run.outputSummary(),
                    run.errorMessage(),
                    run.stopTriggered(),
                    started,
                    run.finishedAt(),
                    now,
                    updated);
            store.put(normalized.id(), normalized);
        } finally {
            writeLock.unlock();
        }
    }

    @Override
    public Optional<ScheduledTaskRunRecord> findById(String id) {
        if (id == null) {
            return Optional.empty();
        }
        return Optional.ofNullable(store.get(id));
    }

    @Override
    public int markCompleted(String id, String outputSummary, boolean stopTriggered) {
        if (id == null) {
            return 0;
        }
        writeLock.lock();
        try {
            ScheduledTaskRunRecord existing = store.get(id);
            if (existing == null) {
                return 0;
            }
            Instant now = Instant.now();
            store.put(
                    id,
                    new ScheduledTaskRunRecord(
                            existing.id(),
                            existing.taskId(),
                            existing.userId(),
                            existing.threadId(),
                            existing.triggerType(),
                            stopTriggered ? "stopped" : "completed",
                            outputSummary == null ? "" : outputSummary,
                            existing.errorMessage(),
                            stopTriggered,
                            existing.startedAt(),
                            now,
                            existing.createdAt(),
                            now));
            return 1;
        } finally {
            writeLock.unlock();
        }
    }

    @Override
    public int markFailed(String id, String errorMessage) {
        if (id == null) {
            return 0;
        }
        writeLock.lock();
        try {
            ScheduledTaskRunRecord existing = store.get(id);
            if (existing == null) {
                return 0;
            }
            Instant now = Instant.now();
            store.put(
                    id,
                    new ScheduledTaskRunRecord(
                            existing.id(),
                            existing.taskId(),
                            existing.userId(),
                            existing.threadId(),
                            existing.triggerType(),
                            "failed",
                            existing.outputSummary(),
                            errorMessage,
                            existing.stopTriggered(),
                            existing.startedAt(),
                            now,
                            existing.createdAt(),
                            now));
            return 1;
        } finally {
            writeLock.unlock();
        }
    }

    @Override
    public List<ScheduledTaskRunRecord> listByTask(String taskId, int limit) {
        if (taskId == null) {
            return List.of();
        }
        int safeLimit = Math.max(1, Math.min(limit, 200));
        return store.values().stream()
                .filter(r -> Objects.equals(taskId, r.taskId()))
                .sorted(Comparator.comparing(
                                ScheduledTaskRunRecord::startedAt, Comparator.nullsLast(Comparator.naturalOrder()))
                        .reversed())
                .limit(safeLimit)
                .toList();
    }
}
