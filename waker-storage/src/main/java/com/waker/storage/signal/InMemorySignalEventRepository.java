package com.waker.storage.signal;

import java.time.Instant;
import java.util.Comparator;
import java.util.List;
import java.util.Objects;
import java.util.Optional;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.locks.ReentrantLock;

/**
 * Thread-safe in-memory fallback implementation of {@link SignalEventRepository}.
 * Atomically enforces {@code (sourceId, contentHash)} uniqueness via {@link ReentrantLock}
 * without {@code synchronized}.
 */
public class InMemorySignalEventRepository implements SignalEventRepository {

    private final ConcurrentHashMap<String, SignalEventRecord> byId = new ConcurrentHashMap<>();
    private final ConcurrentHashMap<String, String> sourceHashIndex = new ConcurrentHashMap<>();
    private final ReentrantLock writeLock = new ReentrantLock();

    @Override
    public boolean insertIfAbsent(SignalEventRecord record) {
        Objects.requireNonNull(record, "record must not be null");
        Objects.requireNonNull(record.id(), "record.id must not be null");
        Objects.requireNonNull(record.sourceId(), "record.sourceId must not be null");
        Objects.requireNonNull(record.contentHash(), "record.contentHash must not be null");

        String dedupKey = dedupKey(record.sourceId(), record.contentHash());
        writeLock.lock();
        try {
            if (byId.containsKey(record.id()) || sourceHashIndex.containsKey(dedupKey)) {
                return false;
            }
            Instant now = record.createdAt() != null ? record.createdAt() : Instant.now();
            SignalEventRecord normalized = new SignalEventRecord(
                    record.id(),
                    record.sourceId(),
                    record.contentHash(),
                    record.title() == null ? "" : record.title(),
                    record.url(),
                    record.payloadJson() == null ? "{}" : record.payloadJson(),
                    record.relevanceScore(),
                    (record.gateDecision() == null || record.gateDecision().isBlank())
                            ? "pending"
                            : record.gateDecision(),
                    record.gateReason() == null ? "" : record.gateReason(),
                    record.sessionId(),
                    record.employeeId(),
                    record.processedAt(),
                    now);
            byId.put(normalized.id(), normalized);
            sourceHashIndex.put(dedupKey, normalized.id());
            return true;
        } finally {
            writeLock.unlock();
        }
    }

    @Override
    public boolean existsBySourceAndHash(String sourceId, String contentHash) {
        if (sourceId == null || contentHash == null) {
            return false;
        }
        return sourceHashIndex.containsKey(dedupKey(sourceId, contentHash));
    }

    @Override
    public Optional<SignalEventRecord> findById(String id) {
        if (id == null) {
            return Optional.empty();
        }
        return Optional.ofNullable(byId.get(id));
    }

    @Override
    public Optional<SignalEventRecord> findBySourceAndHash(String sourceId, String contentHash) {
        if (sourceId == null || contentHash == null) {
            return Optional.empty();
        }
        String id = sourceHashIndex.get(dedupKey(sourceId, contentHash));
        return id == null ? Optional.empty() : Optional.ofNullable(byId.get(id));
    }

    @Override
    public List<SignalEventRecord> listBySource(String sourceId, int limit, int offset) {
        if (sourceId == null) {
            return List.of();
        }
        int safeLimit = Math.max(1, Math.min(limit, 500));
        int safeOffset = Math.max(0, offset);
        return byId.values().stream()
                .filter(e -> Objects.equals(sourceId, e.sourceId()))
                .sorted(Comparator.comparing(
                                SignalEventRecord::createdAt, Comparator.nullsLast(Comparator.naturalOrder()))
                        .reversed())
                .skip(safeOffset)
                .limit(safeLimit)
                .toList();
    }

    @Override
    public List<SignalEventRecord> listByGateDecision(String gateDecision, int limit) {
        if (gateDecision == null) {
            return List.of();
        }
        int safeLimit = Math.max(1, Math.min(limit, 500));
        return byId.values().stream()
                .filter(e -> Objects.equals(gateDecision, e.gateDecision()))
                .sorted(Comparator.comparing(
                                SignalEventRecord::createdAt, Comparator.nullsLast(Comparator.naturalOrder()))
                        .reversed())
                .limit(safeLimit)
                .toList();
    }

    @Override
    public int updateGateResult(
            String id,
            Double relevanceScore,
            String gateDecision,
            String gateReason,
            String sessionId,
            String employeeId,
            Instant processedAt) {
        if (id == null) {
            return 0;
        }
        writeLock.lock();
        try {
            SignalEventRecord existing = byId.get(id);
            if (existing == null) {
                return 0;
            }
            Instant processed = processedAt == null ? Instant.now() : processedAt;
            byId.put(
                    id,
                    new SignalEventRecord(
                            existing.id(),
                            existing.sourceId(),
                            existing.contentHash(),
                            existing.title(),
                            existing.url(),
                            existing.payloadJson(),
                            relevanceScore,
                            gateDecision,
                            gateReason == null ? "" : gateReason,
                            sessionId,
                            employeeId,
                            processed,
                            existing.createdAt()));
            return 1;
        } finally {
            writeLock.unlock();
        }
    }

    @Override
    public int deleteById(String id) {
        if (id == null) {
            return 0;
        }
        writeLock.lock();
        try {
            SignalEventRecord removed = byId.remove(id);
            if (removed == null) {
                return 0;
            }
            sourceHashIndex.remove(dedupKey(removed.sourceId(), removed.contentHash()), id);
            return 1;
        } finally {
            writeLock.unlock();
        }
    }

    private static String dedupKey(String sourceId, String contentHash) {
        return sourceId + "\0" + contentHash;
    }
}
