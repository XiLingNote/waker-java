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
 * Thread-safe in-memory fallback implementation of {@link SignalSourceRepository}.
 * Uses {@link ConcurrentHashMap} and {@link ReentrantLock} without {@code synchronized} for virtual-thread safety.
 */
public class InMemorySignalSourceRepository implements SignalSourceRepository {

    private final ConcurrentHashMap<String, SignalSourceRecord> store = new ConcurrentHashMap<>();
    private final ReentrantLock writeLock = new ReentrantLock();

    @Override
    public void create(SignalSourceRecord record) {
        Objects.requireNonNull(record, "record must not be null");
        Objects.requireNonNull(record.id(), "record.id must not be null");
        Objects.requireNonNull(record.userId(), "record.userId must not be null");
        Objects.requireNonNull(record.projectId(), "record.projectId must not be null");

        writeLock.lock();
        try {
            if (store.containsKey(record.id())) {
                throw new WakerException(ErrorCode.CONFLICT, "Signal source already exists: " + record.id());
            }
            Instant now = record.createdAt() != null ? record.createdAt() : Instant.now();
            Instant updated = record.updatedAt() != null ? record.updatedAt() : now;
            String employeeId =
                    (record.employeeId() == null || record.employeeId().isBlank())
                            ? "general-assistant"
                            : record.employeeId();
            SignalSourceRecord normalized = new SignalSourceRecord(
                    record.id(),
                    record.userId(),
                    record.projectId(),
                    employeeId,
                    record.name(),
                    record.sourceType(),
                    record.endpointUrl(),
                    record.configJson() == null ? "{}" : record.configJson(),
                    record.cronExpr(),
                    record.enabled(),
                    record.lastPolledAt(),
                    record.lastFingerprint(),
                    now,
                    updated);
            store.put(normalized.id(), normalized);
        } finally {
            writeLock.unlock();
        }
    }

    @Override
    public Optional<SignalSourceRecord> findById(String id) {
        if (id == null) {
            return Optional.empty();
        }
        return Optional.ofNullable(store.get(id));
    }

    @Override
    public Optional<SignalSourceRecord> findByIdAndUser(String id, String userId) {
        if (id == null || userId == null) {
            return Optional.empty();
        }
        SignalSourceRecord record = store.get(id);
        if (record == null || !Objects.equals(userId, record.userId())) {
            return Optional.empty();
        }
        return Optional.of(record);
    }

    @Override
    public List<SignalSourceRecord> listByProject(String projectId, String userId) {
        if (projectId == null || userId == null) {
            return List.of();
        }
        return store.values().stream()
                .filter(s -> Objects.equals(projectId, s.projectId()) && Objects.equals(userId, s.userId()))
                .sorted(Comparator.comparing(
                                SignalSourceRecord::createdAt, Comparator.nullsLast(Comparator.naturalOrder()))
                        .reversed())
                .toList();
    }

    @Override
    public List<SignalSourceRecord> listEnabled() {
        return store.values().stream()
                .filter(SignalSourceRecord::enabled)
                .sorted(Comparator.comparing(
                        SignalSourceRecord::createdAt, Comparator.nullsLast(Comparator.naturalOrder())))
                .toList();
    }

    @Override
    public int update(
            String id,
            String userId,
            String name,
            String endpointUrl,
            String configJson,
            String cronExpr,
            String employeeId,
            boolean enabled) {
        if (id == null || userId == null) {
            return 0;
        }
        String safeEmployee = (employeeId == null || employeeId.isBlank()) ? "general-assistant" : employeeId;
        writeLock.lock();
        try {
            SignalSourceRecord existing = store.get(id);
            if (existing == null || !Objects.equals(userId, existing.userId())) {
                return 0;
            }
            store.put(
                    id,
                    new SignalSourceRecord(
                            existing.id(),
                            existing.userId(),
                            existing.projectId(),
                            safeEmployee,
                            name,
                            existing.sourceType(),
                            endpointUrl,
                            configJson == null ? "{}" : configJson,
                            cronExpr,
                            enabled,
                            existing.lastPolledAt(),
                            existing.lastFingerprint(),
                            existing.createdAt(),
                            Instant.now()));
            return 1;
        } finally {
            writeLock.unlock();
        }
    }

    @Override
    public int updatePollState(String id, Instant lastPolledAt, String lastFingerprint) {
        if (id == null) {
            return 0;
        }
        writeLock.lock();
        try {
            SignalSourceRecord existing = store.get(id);
            if (existing == null) {
                return 0;
            }
            Instant now = Instant.now();
            Instant polled = lastPolledAt == null ? now : lastPolledAt;
            store.put(
                    id,
                    new SignalSourceRecord(
                            existing.id(),
                            existing.userId(),
                            existing.projectId(),
                            existing.employeeId(),
                            existing.name(),
                            existing.sourceType(),
                            existing.endpointUrl(),
                            existing.configJson(),
                            existing.cronExpr(),
                            existing.enabled(),
                            polled,
                            lastFingerprint,
                            existing.createdAt(),
                            now));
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
            SignalSourceRecord existing = store.get(id);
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
