package com.waker.storage.run;

import java.time.Instant;
import java.util.Comparator;
import java.util.List;
import java.util.Locale;
import java.util.Objects;
import java.util.Optional;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.locks.ReentrantLock;

/**
 * Thread-safe in-memory fallback implementation of {@link RunRepository} using {@link ConcurrentHashMap}
 * and {@link ReentrantLock} (zero {@code synchronized} blocks for JDK 21 virtual thread safety).
 */
public class InMemoryRunRepository implements RunRepository {

    private static final int MAX_PAGE_SIZE = 200;
    private static final Comparator<RunRecord> NEWEST_FIRST = Comparator.comparing(
                    RunRecord::effectiveTimestamp, Comparator.nullsLast(Comparator.naturalOrder()))
            .thenComparing(RunRecord::createdAt, Comparator.nullsLast(Comparator.naturalOrder()))
            .thenComparing(RunRecord::runId, Comparator.nullsLast(Comparator.naturalOrder()))
            .reversed();

    private final ConcurrentHashMap<String, RunRecord> byRunId = new ConcurrentHashMap<>();
    private final ReentrantLock writeLock = new ReentrantLock();

    @Override
    public void upsert(RunRecord record) {
        Objects.requireNonNull(record, "record must not be null");
        Objects.requireNonNull(record.runId(), "record.runId must not be null");
        Objects.requireNonNull(record.threadId(), "record.threadId must not be null");
        Objects.requireNonNull(record.userId(), "record.userId must not be null");

        writeLock.lock();
        try {
            RunRecord existing = byRunId.get(record.runId());
            Instant now = Instant.now();
            Instant createdAt = existing != null && existing.createdAt() != null
                    ? existing.createdAt()
                    : (record.createdAt() != null ? record.createdAt() : now);
            Instant startedAt = record.startedAt() != null
                    ? record.startedAt()
                    : (existing != null && existing.startedAt() != null ? existing.startedAt() : createdAt);
            Instant finishedAt = record.finishedAt() != null
                    ? record.finishedAt()
                    : (existing != null ? existing.finishedAt() : null);
            Instant updatedAt = record.updatedAt() != null ? record.updatedAt() : now;
            String modelName =
                    record.modelName() != null ? record.modelName() : (existing != null ? existing.modelName() : null);
            String status = (record.status() == null || record.status().isBlank())
                    ? "completed"
                    : record.status().trim();
            String inputJson = record.inputJson() == null || record.inputJson().isBlank() ? "{}" : record.inputJson();
            String outputJson =
                    record.outputJson() == null || record.outputJson().isBlank() ? "{}" : record.outputJson();
            String tokenUsageJson =
                    record.tokenUsageJson() == null || record.tokenUsageJson().isBlank()
                            ? "{}"
                            : record.tokenUsageJson();

            byRunId.put(
                    record.runId(),
                    new RunRecord(
                            record.runId(),
                            record.threadId(),
                            record.userId(),
                            record.idempotencyKey() != null
                                    ? record.idempotencyKey()
                                    : (existing != null ? existing.idempotencyKey() : null),
                            status,
                            modelName,
                            inputJson,
                            outputJson,
                            record.errorCode(),
                            record.errorMessage(),
                            tokenUsageJson,
                            startedAt,
                            finishedAt,
                            createdAt,
                            updatedAt));
        } finally {
            writeLock.unlock();
        }
    }

    @Override
    public Optional<RunRecord> findById(String runId) {
        if (runId == null || runId.isBlank()) {
            return Optional.empty();
        }
        return Optional.ofNullable(byRunId.get(runId.trim()));
    }

    @Override
    public List<RunRecord> listByUserSince(String userId, Instant since) {
        if (userId == null || userId.isBlank()) {
            return List.of();
        }
        String trimmedUser = userId.trim();
        return byRunId.values().stream()
                .filter(r -> Objects.equals(trimmedUser, r.userId()))
                .filter(r -> {
                    if (since == null) {
                        return true;
                    }
                    Instant ts = r.effectiveTimestamp();
                    return ts != null && !ts.isBefore(since);
                })
                .sorted(NEWEST_FIRST)
                .toList();
    }

    @Override
    public List<RunRecord> listByUserPaged(String userId, String statusFilter, int limit, int offset) {
        if (userId == null || userId.isBlank()) {
            return List.of();
        }
        int safeLimit = Math.max(1, Math.min(limit, MAX_PAGE_SIZE));
        int safeOffset = Math.max(0, offset);
        String trimmedUser = userId.trim();
        List<String> statuses = RunRepository.expandStatusFilter(statusFilter);
        return byRunId.values().stream()
                .filter(r -> Objects.equals(trimmedUser, r.userId()))
                .filter(r -> matchesStatus(r.status(), statuses))
                .sorted(NEWEST_FIRST)
                .skip(safeOffset)
                .limit(safeLimit)
                .toList();
    }

    @Override
    public long countByUser(String userId, String statusFilter) {
        if (userId == null || userId.isBlank()) {
            return 0L;
        }
        String trimmedUser = userId.trim();
        List<String> statuses = RunRepository.expandStatusFilter(statusFilter);
        return byRunId.values().stream()
                .filter(r -> Objects.equals(trimmedUser, r.userId()))
                .filter(r -> matchesStatus(r.status(), statuses))
                .count();
    }

    @Override
    public List<RunRecord> listByThreadAndUser(String threadId, String userId) {
        if (threadId == null || threadId.isBlank() || userId == null || userId.isBlank()) {
            return List.of();
        }
        String trimmedThread = threadId.trim();
        String trimmedUser = userId.trim();
        return byRunId.values().stream()
                .filter(r -> Objects.equals(trimmedThread, r.threadId()) && Objects.equals(trimmedUser, r.userId()))
                .sorted(NEWEST_FIRST)
                .toList();
    }

    private static boolean matchesStatus(String recordStatus, List<String> allowedStatuses) {
        if (allowedStatuses.isEmpty()) {
            return true;
        }
        if (recordStatus == null) {
            return false;
        }
        return allowedStatuses.contains(recordStatus.trim().toLowerCase(Locale.ROOT));
    }
}
