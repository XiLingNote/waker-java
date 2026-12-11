package com.waker.storage.signal;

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
 * Thread-safe in-memory fallback implementation of {@link ProactiveDigestRepository}.
 * Uses {@link ConcurrentHashMap} and {@link ReentrantLock} without {@code synchronized} for virtual-thread safety.
 */
public class InMemoryProactiveDigestRepository implements ProactiveDigestRepository {

    private final ConcurrentHashMap<String, ProactiveDigestRecord> store = new ConcurrentHashMap<>();
    private final ReentrantLock writeLock = new ReentrantLock();

    @Override
    public void create(ProactiveDigestRecord record) {
        Objects.requireNonNull(record, "record must not be null");
        Objects.requireNonNull(record.id(), "record.id must not be null");
        Objects.requireNonNull(record.userId(), "record.userId must not be null");
        Objects.requireNonNull(record.projectId(), "record.projectId must not be null");
        Objects.requireNonNull(record.sessionId(), "record.sessionId must not be null");

        writeLock.lock();
        try {
            if (store.containsKey(record.id())) {
                throw new WakerException(ErrorCode.CONFLICT, "Proactive digest already exists: " + record.id());
            }
            Instant now = record.createdAt() != null ? record.createdAt() : Instant.now();
            Instant updated = record.updatedAt() != null ? record.updatedAt() : now;
            String employeeId =
                    (record.employeeId() == null || record.employeeId().isBlank())
                            ? "general-assistant"
                            : record.employeeId();
            String urgency = (record.urgency() == null || record.urgency().isBlank()) ? "normal" : record.urgency();
            String deliveryChannel = (record.deliveryChannel() == null
                            || record.deliveryChannel().isBlank())
                    ? "web"
                    : record.deliveryChannel();
            String deliveryStatus =
                    (record.deliveryStatus() == null || record.deliveryStatus().isBlank())
                            ? "pending"
                            : record.deliveryStatus();

            ProactiveDigestRecord normalized = new ProactiveDigestRecord(
                    record.id(),
                    record.userId(),
                    record.projectId(),
                    employeeId,
                    record.eventId(),
                    record.sessionId(),
                    record.title() == null ? "" : record.title(),
                    record.summaryMarkdown() == null ? "" : record.summaryMarkdown(),
                    urgency,
                    deliveryChannel,
                    deliveryStatus,
                    record.deliveredAt(),
                    now,
                    updated);
            store.put(normalized.id(), normalized);
        } finally {
            writeLock.unlock();
        }
    }

    @Override
    public Optional<ProactiveDigestRecord> findById(String id) {
        if (id == null) {
            return Optional.empty();
        }
        return Optional.ofNullable(store.get(id));
    }

    @Override
    public Optional<ProactiveDigestRecord> findByIdAndUser(String id, String userId) {
        if (id == null || userId == null) {
            return Optional.empty();
        }
        ProactiveDigestRecord record = store.get(id);
        if (record == null || !Objects.equals(userId, record.userId())) {
            return Optional.empty();
        }
        return Optional.of(record);
    }

    @Override
    public Optional<ProactiveDigestRecord> findBySessionId(String sessionId) {
        if (sessionId == null) {
            return Optional.empty();
        }
        return store.values().stream()
                .filter(d -> Objects.equals(sessionId, d.sessionId()))
                .max(Comparator.comparing(
                        ProactiveDigestRecord::createdAt, Comparator.nullsLast(Comparator.naturalOrder())));
    }

    @Override
    public List<ProactiveDigestRecord> listByUser(String userId, int limit, int offset) {
        if (userId == null) {
            return List.of();
        }
        int safeLimit = Math.max(1, Math.min(limit, 500));
        int safeOffset = Math.max(0, offset);
        return store.values().stream()
                .filter(d -> Objects.equals(userId, d.userId()))
                .sorted(Comparator.comparing(
                                ProactiveDigestRecord::createdAt, Comparator.nullsLast(Comparator.naturalOrder()))
                        .reversed())
                .skip(safeOffset)
                .limit(safeLimit)
                .toList();
    }

    @Override
    public List<ProactiveDigestRecord> listByProject(String projectId, String userId, int limit, int offset) {
        if (projectId == null || userId == null) {
            return List.of();
        }
        int safeLimit = Math.max(1, Math.min(limit, 500));
        int safeOffset = Math.max(0, offset);
        return store.values().stream()
                .filter(d -> Objects.equals(projectId, d.projectId()) && Objects.equals(userId, d.userId()))
                .sorted(Comparator.comparing(
                                ProactiveDigestRecord::createdAt, Comparator.nullsLast(Comparator.naturalOrder()))
                        .reversed())
                .skip(safeOffset)
                .limit(safeLimit)
                .toList();
    }

    @Override
    public List<ProactiveDigestRecord> listByDeliveryStatus(String deliveryStatus, int limit) {
        if (deliveryStatus == null) {
            return List.of();
        }
        int safeLimit = Math.max(1, Math.min(limit, 500));
        return store.values().stream()
                .filter(d -> Objects.equals(deliveryStatus, d.deliveryStatus()))
                .sorted(Comparator.comparing(
                        ProactiveDigestRecord::createdAt, Comparator.nullsLast(Comparator.naturalOrder())))
                .limit(safeLimit)
                .toList();
    }

    @Override
    public int updateDeliveryStatus(String id, String deliveryStatus, Instant deliveredAt) {
        if (id == null) {
            return 0;
        }
        writeLock.lock();
        try {
            ProactiveDigestRecord existing = store.get(id);
            if (existing == null) {
                return 0;
            }
            store.put(
                    id,
                    new ProactiveDigestRecord(
                            existing.id(),
                            existing.userId(),
                            existing.projectId(),
                            existing.employeeId(),
                            existing.eventId(),
                            existing.sessionId(),
                            existing.title(),
                            existing.summaryMarkdown(),
                            existing.urgency(),
                            existing.deliveryChannel(),
                            deliveryStatus,
                            deliveredAt,
                            existing.createdAt(),
                            Instant.now()));
            return 1;
        } finally {
            writeLock.unlock();
        }
    }

    @Override
    public int deleteByIdAndUser(String id, String userId) {
        if (id == null || userId == null) {
            return 0;
        }
        writeLock.lock();
        try {
            ProactiveDigestRecord existing = store.get(id);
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
