package com.waker.knowledge.memory;

import com.waker.common.error.ErrorCode;
import com.waker.common.error.WakerException;
import com.waker.storage.memory.MemoryRecord;
import com.waker.storage.memory.MemoryRepository;
import java.time.Instant;
import java.util.Comparator;
import java.util.List;
import java.util.Locale;
import java.util.Objects;
import java.util.Optional;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.locks.ReentrantLock;

/**
 * Thread-safe in-memory fallback implementation of {@link MemoryRepository} when PostgreSQL is unavailable.
 * Uses {@link ConcurrentHashMap} and {@link ReentrantLock} without {@code synchronized} for JDK 21 virtual threads.
 */
public class InMemoryMemoryRepository implements MemoryRepository {

    private final ConcurrentHashMap<String, MemoryRecord> store = new ConcurrentHashMap<>();
    private final ReentrantLock writeLock = new ReentrantLock();

    @Override
    public void create(MemoryRecord record) {
        Objects.requireNonNull(record, "record must not be null");
        Objects.requireNonNull(record.id(), "record.id must not be null");
        Objects.requireNonNull(record.userId(), "record.userId must not be null");

        writeLock.lock();
        try {
            if (store.containsKey(record.id())) {
                throw new WakerException(ErrorCode.CONFLICT, "Memory already exists: " + record.id());
            }
            Instant now = record.createdAt() != null ? record.createdAt() : Instant.now();
            Instant updated = record.updatedAt() != null ? record.updatedAt() : now;
            Instant accessed = record.lastAccessedAt() != null ? record.lastAccessedAt() : now;
            MemoryRecord normalized = new MemoryRecord(
                    record.id(),
                    record.userId(),
                    normalizeAgent(record.agentName()),
                    record.projectId(),
                    (record.scope() == null || record.scope().isBlank()) ? "global" : record.scope(),
                    record.factText(),
                    record.confidence(),
                    record.correctionBoost(),
                    record.halfLifeDays() <= 0.0 ? 30.0 : record.halfLifeDays(),
                    accessed,
                    record.metadataJson() == null ? "{}" : record.metadataJson(),
                    now,
                    updated);
            store.put(normalized.id(), normalized);
        } finally {
            writeLock.unlock();
        }
    }

    @Override
    public Optional<MemoryRecord> findById(String id) {
        if (id == null) {
            return Optional.empty();
        }
        return Optional.ofNullable(store.get(id));
    }

    @Override
    public List<MemoryRecord> listGlobal(String userId, String agentName) {
        String safeAgent = normalizeAgent(agentName);
        return store.values().stream()
                .filter(r -> Objects.equals(userId, r.userId())
                        && Objects.equals(safeAgent, normalizeAgent(r.agentName()))
                        && "global".equals(r.scope()))
                .sorted(Comparator.comparing(MemoryRecord::updatedAt, Comparator.nullsLast(Comparator.naturalOrder()))
                        .reversed())
                .toList();
    }

    @Override
    public List<MemoryRecord> listByProject(String userId, String projectId) {
        return store.values().stream()
                .filter(r -> Objects.equals(userId, r.userId())
                        && Objects.equals(projectId, r.projectId())
                        && "project".equals(r.scope()))
                .sorted(Comparator.comparing(MemoryRecord::updatedAt, Comparator.nullsLast(Comparator.naturalOrder()))
                        .reversed())
                .toList();
    }

    @Override
    public List<MemoryRecord> listByUserAndScope(String userId, String scope) {
        return store.values().stream()
                .filter(r -> Objects.equals(userId, r.userId()) && Objects.equals(scope, r.scope()))
                .sorted(Comparator.comparing(
                                MemoryRecord::lastAccessedAt, Comparator.nullsLast(Comparator.naturalOrder()))
                        .reversed())
                .toList();
    }

    @Override
    public int updateFact(String id, String userId, String factText, double confidence, double correctionBoost) {
        if (id == null || userId == null) {
            return 0;
        }
        writeLock.lock();
        try {
            MemoryRecord existing = store.get(id);
            if (existing == null || !Objects.equals(userId, existing.userId())) {
                return 0;
            }
            Instant now = Instant.now();
            MemoryRecord updated = new MemoryRecord(
                    existing.id(),
                    existing.userId(),
                    existing.agentName(),
                    existing.projectId(),
                    existing.scope(),
                    factText,
                    confidence,
                    correctionBoost,
                    existing.halfLifeDays(),
                    now,
                    existing.metadataJson(),
                    existing.createdAt(),
                    now);
            store.put(id, updated);
            return 1;
        } finally {
            writeLock.unlock();
        }
    }

    @Override
    public int touchAccessed(String id, Instant accessedAt) {
        if (id == null) {
            return 0;
        }
        writeLock.lock();
        try {
            MemoryRecord existing = store.get(id);
            if (existing == null) {
                return 0;
            }
            Instant ts = accessedAt == null ? Instant.now() : accessedAt;
            MemoryRecord updated = new MemoryRecord(
                    existing.id(),
                    existing.userId(),
                    existing.agentName(),
                    existing.projectId(),
                    existing.scope(),
                    existing.factText(),
                    existing.confidence(),
                    existing.correctionBoost(),
                    existing.halfLifeDays(),
                    ts,
                    existing.metadataJson(),
                    existing.createdAt(),
                    ts);
            store.put(id, updated);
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
            MemoryRecord existing = store.get(id);
            if (existing == null || !Objects.equals(userId, existing.userId())) {
                return 0;
            }
            store.remove(id);
            return 1;
        } finally {
            writeLock.unlock();
        }
    }

    @Override
    public int deleteByIds(List<String> ids) {
        if (ids == null || ids.isEmpty()) {
            return 0;
        }
        writeLock.lock();
        try {
            int deleted = 0;
            for (String id : ids) {
                if (id != null && store.remove(id) != null) {
                    deleted++;
                }
            }
            return deleted;
        } finally {
            writeLock.unlock();
        }
    }

    private static String normalizeAgent(String agentName) {
        return (agentName == null || agentName.isBlank())
                ? "default"
                : agentName.trim().toLowerCase(Locale.ROOT);
    }
}
