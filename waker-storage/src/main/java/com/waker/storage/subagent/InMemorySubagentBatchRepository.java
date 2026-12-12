package com.waker.storage.subagent;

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
 * Thread-safe, zero-{@code synchronized} in-memory implementation of {@link SubagentBatchRepository}
 * for standalone/no-database profiles and unit tests.
 */
public final class InMemorySubagentBatchRepository implements SubagentBatchRepository {

    private final ConcurrentHashMap<String, SubagentBatchRecord> batches = new ConcurrentHashMap<>();
    private final ConcurrentHashMap<String, SubagentBatchItemRecord> items = new ConcurrentHashMap<>();
    private final ReentrantLock lock = new ReentrantLock();

    @Override
    public void createBatch(SubagentBatchRecord batch) {
        Objects.requireNonNull(batch, "batch must not be null");
        Objects.requireNonNull(batch.id(), "batch.id must not be null");
        Objects.requireNonNull(batch.userId(), "batch.userId must not be null");
        Objects.requireNonNull(batch.threadId(), "batch.threadId must not be null");
        Instant now = batch.createdAt() != null ? batch.createdAt() : Instant.now();
        Instant updated = batch.updatedAt() != null ? batch.updatedAt() : now;
        SubagentBatchRecord normalized = new SubagentBatchRecord(
                batch.id(),
                batch.userId(),
                batch.threadId(),
                batch.runId() == null ? "" : batch.runId(),
                (batch.status() == null || batch.status().isBlank()) ? "pending" : batch.status(),
                batch.summaryText() == null ? "" : batch.summaryText(),
                batch.artifactsJson() == null ? "{}" : batch.artifactsJson(),
                batch.acceptanceJson() == null ? "{}" : batch.acceptanceJson(),
                now,
                updated);
        lock.lock();
        try {
            if (batches.putIfAbsent(normalized.id(), normalized) != null) {
                throw new WakerException(ErrorCode.CONFLICT, "Subagent batch already exists: " + normalized.id());
            }
        } finally {
            lock.unlock();
        }
    }

    @Override
    public void createItem(SubagentBatchItemRecord item) {
        Objects.requireNonNull(item, "item must not be null");
        Objects.requireNonNull(item.id(), "item.id must not be null");
        Objects.requireNonNull(item.batchId(), "item.batchId must not be null");
        Objects.requireNonNull(item.itemKey(), "item.itemKey must not be null");
        Instant now = item.createdAt() != null ? item.createdAt() : Instant.now();
        Instant updated = item.updatedAt() != null ? item.updatedAt() : now;
        SubagentBatchItemRecord normalized = new SubagentBatchItemRecord(
                item.id(),
                item.batchId(),
                item.itemKey(),
                (item.roleName() == null || item.roleName().isBlank()) ? "general_purpose" : item.roleName(),
                item.modelName(),
                item.prompt() == null ? "" : item.prompt(),
                item.dependsOnJson() == null ? "[]" : item.dependsOnJson(),
                (item.status() == null || item.status().isBlank()) ? "pending" : item.status(),
                item.leaseOwner(),
                item.leaseExpiresAt(),
                item.resultSummary() == null ? "" : item.resultSummary(),
                item.sourcesJson() == null ? "[]" : item.sourcesJson(),
                item.artifactsJson() == null ? "{}" : item.artifactsJson(),
                item.errorMessage(),
                item.startedAt(),
                item.finishedAt(),
                now,
                updated);
        lock.lock();
        try {
            if (!batches.containsKey(normalized.batchId())) {
                throw new WakerException(ErrorCode.NOT_FOUND, "Subagent batch not found: " + normalized.batchId());
            }
            if (items.containsKey(normalized.id())) {
                throw new WakerException(ErrorCode.CONFLICT, "Subagent batch item already exists: " + normalized.id());
            }
            boolean duplicateKey = items.values().stream()
                    .anyMatch(existing -> Objects.equals(existing.batchId(), normalized.batchId())
                            && Objects.equals(existing.itemKey(), normalized.itemKey()));
            if (duplicateKey) {
                throw new WakerException(
                        ErrorCode.CONFLICT,
                        "Duplicate subagent batch item key '"
                                + normalized.itemKey()
                                + "' in batch "
                                + normalized.batchId());
            }
            items.put(normalized.id(), normalized);
        } finally {
            lock.unlock();
        }
    }

    @Override
    public Optional<SubagentBatchRecord> findBatch(String batchId) {
        if (batchId == null || batchId.isBlank()) {
            return Optional.empty();
        }
        return Optional.ofNullable(batches.get(batchId));
    }

    @Override
    public Optional<SubagentBatchRecord> findBatchByIdAndUser(String batchId, String userId) {
        if (batchId == null || batchId.isBlank() || userId == null || userId.isBlank()) {
            return Optional.empty();
        }
        SubagentBatchRecord rec = batches.get(batchId);
        if (rec == null || !Objects.equals(rec.userId(), userId)) {
            return Optional.empty();
        }
        return Optional.of(rec);
    }

    @Override
    public List<SubagentBatchRecord> listBatchesByThread(String threadId, String userId, int limit, int offset) {
        if (threadId == null || threadId.isBlank() || userId == null || userId.isBlank()) {
            return List.of();
        }
        int safeLimit = Math.max(1, Math.min(limit, 200));
        int safeOffset = Math.max(0, offset);
        return batches.values().stream()
                .filter(b -> Objects.equals(b.threadId(), threadId) && Objects.equals(b.userId(), userId))
                .sorted(Comparator.comparing(
                                SubagentBatchRecord::createdAt, Comparator.nullsLast(Comparator.reverseOrder()))
                        .thenComparing(SubagentBatchRecord::id, Comparator.reverseOrder()))
                .skip(safeOffset)
                .limit(safeLimit)
                .toList();
    }

    @Override
    public int updateBatchStatus(
            String batchId, String status, String summaryText, String artifactsJson, String acceptanceJson) {
        if (batchId == null || batchId.isBlank()) {
            return 0;
        }
        lock.lock();
        try {
            SubagentBatchRecord existing = batches.get(batchId);
            if (existing == null) {
                return 0;
            }
            SubagentBatchRecord updated = new SubagentBatchRecord(
                    existing.id(),
                    existing.userId(),
                    existing.threadId(),
                    existing.runId(),
                    status,
                    summaryText == null ? "" : summaryText,
                    artifactsJson == null ? "{}" : artifactsJson,
                    acceptanceJson == null ? "{}" : acceptanceJson,
                    existing.createdAt(),
                    Instant.now());
            batches.put(batchId, updated);
            return 1;
        } finally {
            lock.unlock();
        }
    }

    @Override
    public Optional<SubagentBatchItemRecord> findItem(String itemId) {
        if (itemId == null || itemId.isBlank()) {
            return Optional.empty();
        }
        return Optional.ofNullable(items.get(itemId));
    }

    @Override
    public List<SubagentBatchItemRecord> listItems(String batchId) {
        if (batchId == null || batchId.isBlank()) {
            return List.of();
        }
        return items.values().stream()
                .filter(item -> Objects.equals(item.batchId(), batchId))
                .sorted(Comparator.comparing(
                                SubagentBatchItemRecord::createdAt, Comparator.nullsLast(Comparator.naturalOrder()))
                        .thenComparing(SubagentBatchItemRecord::id))
                .toList();
    }

    @Override
    public int acquireLease(String itemId, String leaseOwner, Instant expiresAt) {
        if (itemId == null || itemId.isBlank()) {
            return 0;
        }
        lock.lock();
        try {
            SubagentBatchItemRecord existing = items.get(itemId);
            if (existing == null) {
                return 0;
            }
            Instant now = Instant.now();
            boolean canAcquire = "pending".equals(existing.status())
                    || ("running".equals(existing.status())
                            && existing.leaseExpiresAt() != null
                            && existing.leaseExpiresAt().isBefore(now));
            if (!canAcquire) {
                return 0;
            }
            Instant safeExpires = expiresAt == null ? now.plusSeconds(300) : expiresAt;
            items.put(
                    itemId,
                    new SubagentBatchItemRecord(
                            existing.id(),
                            existing.batchId(),
                            existing.itemKey(),
                            existing.roleName(),
                            existing.modelName(),
                            existing.prompt(),
                            existing.dependsOnJson(),
                            "running",
                            leaseOwner,
                            safeExpires,
                            existing.resultSummary(),
                            existing.sourcesJson(),
                            existing.artifactsJson(),
                            null,
                            now,
                            null,
                            existing.createdAt(),
                            now));
            return 1;
        } finally {
            lock.unlock();
        }
    }

    @Override
    public int markItemCompleted(String itemId, String resultSummary, String sourcesJson, String artifactsJson) {
        if (itemId == null || itemId.isBlank()) {
            return 0;
        }
        lock.lock();
        try {
            SubagentBatchItemRecord existing = items.get(itemId);
            if (existing == null) {
                return 0;
            }
            Instant now = Instant.now();
            items.put(
                    itemId,
                    new SubagentBatchItemRecord(
                            existing.id(),
                            existing.batchId(),
                            existing.itemKey(),
                            existing.roleName(),
                            existing.modelName(),
                            existing.prompt(),
                            existing.dependsOnJson(),
                            "completed",
                            null,
                            null,
                            resultSummary == null ? "" : resultSummary,
                            sourcesJson == null ? "[]" : sourcesJson,
                            artifactsJson == null ? "{}" : artifactsJson,
                            null,
                            existing.startedAt(),
                            now,
                            existing.createdAt(),
                            now));
            return 1;
        } finally {
            lock.unlock();
        }
    }

    @Override
    public int markItemFailed(String itemId, String errorMessage) {
        if (itemId == null || itemId.isBlank()) {
            return 0;
        }
        lock.lock();
        try {
            SubagentBatchItemRecord existing = items.get(itemId);
            if (existing == null) {
                return 0;
            }
            Instant now = Instant.now();
            items.put(
                    itemId,
                    new SubagentBatchItemRecord(
                            existing.id(),
                            existing.batchId(),
                            existing.itemKey(),
                            existing.roleName(),
                            existing.modelName(),
                            existing.prompt(),
                            existing.dependsOnJson(),
                            "failed",
                            null,
                            null,
                            existing.resultSummary(),
                            existing.sourcesJson(),
                            existing.artifactsJson(),
                            errorMessage,
                            existing.startedAt(),
                            now,
                            existing.createdAt(),
                            now));
            return 1;
        } finally {
            lock.unlock();
        }
    }

    @Override
    public int markItemCancelled(String itemId, String reason) {
        if (itemId == null || itemId.isBlank()) {
            return 0;
        }
        lock.lock();
        try {
            SubagentBatchItemRecord existing = items.get(itemId);
            if (existing == null
                    || (!"pending".equals(existing.status()) && !"running".equals(existing.status()))) {
                return 0;
            }
            Instant now = Instant.now();
            items.put(
                    itemId,
                    new SubagentBatchItemRecord(
                            existing.id(),
                            existing.batchId(),
                            existing.itemKey(),
                            existing.roleName(),
                            existing.modelName(),
                            existing.prompt(),
                            existing.dependsOnJson(),
                            "cancelled",
                            null,
                            null,
                            existing.resultSummary(),
                            existing.sourcesJson(),
                            existing.artifactsJson(),
                            reason,
                            existing.startedAt(),
                            now,
                            existing.createdAt(),
                            now));
            return 1;
        } finally {
            lock.unlock();
        }
    }

    @Override
    public int resetItemForRetry(String itemId) {
        if (itemId == null || itemId.isBlank()) {
            return 0;
        }
        lock.lock();
        try {
            SubagentBatchItemRecord existing = items.get(itemId);
            if (existing == null
                    || (!"failed".equals(existing.status()) && !"cancelled".equals(existing.status()))) {
                return 0;
            }
            Instant now = Instant.now();
            items.put(
                    itemId,
                    new SubagentBatchItemRecord(
                            existing.id(),
                            existing.batchId(),
                            existing.itemKey(),
                            existing.roleName(),
                            existing.modelName(),
                            existing.prompt(),
                            existing.dependsOnJson(),
                            "pending",
                            null,
                            null,
                            "",
                            existing.sourcesJson(),
                            existing.artifactsJson(),
                            null,
                            null,
                            null,
                            existing.createdAt(),
                            now));
            return 1;
        } finally {
            lock.unlock();
        }
    }
}
