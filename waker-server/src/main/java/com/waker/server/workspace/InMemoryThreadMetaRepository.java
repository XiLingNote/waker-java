package com.waker.server.workspace;

import com.waker.common.error.ErrorCode;
import com.waker.common.error.WakerException;
import com.waker.storage.thread.ThreadMetaJsonHelper;
import com.waker.storage.thread.ThreadMetaRecord;
import com.waker.storage.thread.ThreadMetaRepository;
import java.time.Instant;
import java.util.Comparator;
import java.util.List;
import java.util.Locale;
import java.util.Objects;
import java.util.Optional;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.locks.ReentrantLock;

/**
 * Thread-safe in-memory fallback implementation of {@link ThreadMetaRepository} for standalone/no-DB execution.
 */
public class InMemoryThreadMetaRepository implements ThreadMetaRepository {

    private final ConcurrentHashMap<String, ThreadMetaRecord> store = new ConcurrentHashMap<>();
    private final ReentrantLock writeLock = new ReentrantLock();

    @Override
    public void create(ThreadMetaRecord thread) {
        Objects.requireNonNull(thread, "thread must not be null");
        Objects.requireNonNull(thread.threadId(), "thread.threadId must not be null");
        Objects.requireNonNull(thread.userId(), "thread.userId must not be null");

        writeLock.lock();
        try {
            if (store.containsKey(thread.threadId())) {
                throw new WakerException(ErrorCode.CONFLICT, "Thread already exists: " + thread.threadId());
            }
            Instant now = thread.createdAt() != null ? thread.createdAt() : Instant.now();
            Instant updated = thread.updatedAt() != null ? thread.updatedAt() : now;
            ThreadMetaRecord normalized = new ThreadMetaRecord(
                    thread.threadId(),
                    thread.userId(),
                    thread.projectId(),
                    thread.title() == null ? "" : thread.title(),
                    thread.agentName() == null || thread.agentName().isBlank() ? "default" : thread.agentName(),
                    thread.status() == null || thread.status().isBlank() ? "idle" : thread.status(),
                    thread.messageSeq(),
                    thread.goalStateJson() == null ? "{}" : thread.goalStateJson(),
                    thread.metadataJson() == null ? "{}" : thread.metadataJson(),
                    thread.deletedAt(),
                    now,
                    updated);
            store.put(normalized.threadId(), normalized);
        } finally {
            writeLock.unlock();
        }
    }

    @Override
    public Optional<ThreadMetaRecord> findById(String threadId) {
        if (threadId == null) {
            return Optional.empty();
        }
        ThreadMetaRecord record = store.get(threadId);
        if (record == null || record.deletedAt() != null) {
            return Optional.empty();
        }
        return Optional.of(record);
    }

    @Override
    public Optional<ThreadMetaRecord> findByIdAndUser(String threadId, String userId) {
        if (threadId == null || userId == null) {
            return Optional.empty();
        }
        ThreadMetaRecord record = store.get(threadId);
        if (record == null || record.deletedAt() != null || !Objects.equals(userId, record.userId())) {
            return Optional.empty();
        }
        return Optional.of(record);
    }

    @Override
    public List<ThreadMetaRecord> listByUser(String userId, int limit, int offset) {
        int safeLimit = Math.max(1, Math.min(limit, 200));
        int safeOffset = Math.max(0, offset);
        return store.values().stream()
                .filter(t -> t.deletedAt() == null && Objects.equals(userId, t.userId()))
                .filter(t -> !ThreadMetaJsonHelper.isInternalSystemThread(t))
                .sorted(Comparator.comparing(
                                ThreadMetaRecord::updatedAt, Comparator.nullsLast(Comparator.naturalOrder()))
                        .reversed())
                .skip(safeOffset)
                .limit(safeLimit)
                .toList();
    }

    @Override
    public List<ThreadMetaRecord> listByProjectAndUser(String projectId, String userId, int limit, int offset) {
        int safeLimit = Math.max(1, Math.min(limit, 200));
        int safeOffset = Math.max(0, offset);
        return store.values().stream()
                .filter(t -> t.deletedAt() == null
                        && Objects.equals(projectId, t.projectId())
                        && Objects.equals(userId, t.userId()))
                .filter(t -> !ThreadMetaJsonHelper.isInternalSystemThread(t))
                .sorted(Comparator.comparing(
                                ThreadMetaRecord::updatedAt, Comparator.nullsLast(Comparator.naturalOrder()))
                        .reversed())
                .skip(safeOffset)
                .limit(safeLimit)
                .toList();
    }

    @Override
    public List<ThreadMetaRecord> listByUserFiltered(
            String userId, String projectId, String query, int limit, int offset) {
        return listByUserFiltered(userId, projectId, query, false, false, limit, offset);
    }

    @Override
    public List<ThreadMetaRecord> listByUserFiltered(
            String userId,
            String projectId,
            String query,
            boolean includeArchived,
            boolean archivedOnly,
            int limit,
            int offset) {
        int safeLimit = Math.max(1, Math.min(limit, 200));
        int safeOffset = Math.max(0, offset);
        String trimmedProject = (projectId == null || projectId.isBlank()) ? null : projectId.trim();
        String lowerQuery =
                (query == null || query.isBlank()) ? null : query.trim().toLowerCase(Locale.ROOT);
        return store.values().stream()
                .filter(t -> t.deletedAt() == null && Objects.equals(userId, t.userId()))
                .filter(t -> trimmedProject == null || Objects.equals(trimmedProject, t.projectId()))
                .filter(t -> ThreadMetaJsonHelper.matchesArchiveFilter(t, includeArchived, archivedOnly))
                .filter(t -> lowerQuery == null
                        || (t.title() != null
                                && t.title().toLowerCase(Locale.ROOT).contains(lowerQuery))
                        || (t.threadId() != null
                                && t.threadId().toLowerCase(Locale.ROOT).contains(lowerQuery))
                        || (t.metadataJson() != null
                                && t.metadataJson().toLowerCase(Locale.ROOT).contains(lowerQuery)))
                .sorted(ThreadMetaJsonHelper.PINNED_THEN_UPDATED_DESC)
                .skip(safeOffset)
                .limit(safeLimit)
                .toList();
    }

    @Override
    public int updateProjectId(String threadId, String userId, String projectId) {
        writeLock.lock();
        try {
            ThreadMetaRecord existing = store.get(threadId);
            if (existing == null || existing.deletedAt() != null || !Objects.equals(userId, existing.userId())) {
                return 0;
            }
            store.put(
                    threadId,
                    new ThreadMetaRecord(
                            existing.threadId(),
                            existing.userId(),
                            projectId,
                            existing.title(),
                            existing.agentName(),
                            existing.status(),
                            existing.messageSeq(),
                            existing.goalStateJson(),
                            existing.metadataJson(),
                            existing.deletedAt(),
                            existing.createdAt(),
                            Instant.now()));
            return 1;
        } finally {
            writeLock.unlock();
        }
    }

    @Override
    public int updateMetadata(
            String threadId, String userId, String title, String agentName, String projectId, String metadataJson) {
        writeLock.lock();
        try {
            ThreadMetaRecord existing = store.get(threadId);
            if (existing == null || existing.deletedAt() != null || !Objects.equals(userId, existing.userId())) {
                return 0;
            }
            store.put(
                    threadId,
                    new ThreadMetaRecord(
                            existing.threadId(),
                            existing.userId(),
                            projectId,
                            title == null ? "" : title,
                            agentName == null || agentName.isBlank() ? "general-assistant" : agentName,
                            existing.status(),
                            existing.messageSeq(),
                            existing.goalStateJson(),
                            metadataJson == null || metadataJson.isBlank() ? "{}" : metadataJson,
                            existing.deletedAt(),
                            existing.createdAt(),
                            Instant.now()));
            return 1;
        } finally {
            writeLock.unlock();
        }
    }

    @Override
    public int updateGoalState(String threadId, String userId, String goalStateJson) {
        writeLock.lock();
        try {
            ThreadMetaRecord existing = store.get(threadId);
            if (existing == null || existing.deletedAt() != null || !Objects.equals(userId, existing.userId())) {
                return 0;
            }
            store.put(
                    threadId,
                    new ThreadMetaRecord(
                            existing.threadId(),
                            existing.userId(),
                            existing.projectId(),
                            existing.title(),
                            existing.agentName(),
                            existing.status(),
                            existing.messageSeq(),
                            goalStateJson == null || goalStateJson.isBlank() ? "{}" : goalStateJson,
                            existing.metadataJson(),
                            existing.deletedAt(),
                            existing.createdAt(),
                            Instant.now()));
            return 1;
        } finally {
            writeLock.unlock();
        }
    }

    @Override
    public int updateStatus(String threadId, String status) {
        writeLock.lock();
        try {
            ThreadMetaRecord existing = store.get(threadId);
            if (existing == null) {
                return 0;
            }
            store.put(
                    threadId,
                    new ThreadMetaRecord(
                            existing.threadId(),
                            existing.userId(),
                            existing.projectId(),
                            existing.title(),
                            existing.agentName(),
                            status,
                            existing.messageSeq(),
                            existing.goalStateJson(),
                            existing.metadataJson(),
                            existing.deletedAt(),
                            existing.createdAt(),
                            Instant.now()));
            return 1;
        } finally {
            writeLock.unlock();
        }
    }

    @Override
    public int incrementMessageSeq(String threadId, long delta) {
        writeLock.lock();
        try {
            ThreadMetaRecord existing = store.get(threadId);
            if (existing == null) {
                return 0;
            }
            store.put(
                    threadId,
                    new ThreadMetaRecord(
                            existing.threadId(),
                            existing.userId(),
                            existing.projectId(),
                            existing.title(),
                            existing.agentName(),
                            existing.status(),
                            existing.messageSeq() + delta,
                            existing.goalStateJson(),
                            existing.metadataJson(),
                            existing.deletedAt(),
                            existing.createdAt(),
                            Instant.now()));
            return 1;
        } finally {
            writeLock.unlock();
        }
    }

    @Override
    public int updateTitle(String threadId, String userId, String title) {
        writeLock.lock();
        try {
            ThreadMetaRecord existing = store.get(threadId);
            if (existing == null || existing.deletedAt() != null || !Objects.equals(userId, existing.userId())) {
                return 0;
            }
            store.put(
                    threadId,
                    new ThreadMetaRecord(
                            existing.threadId(),
                            existing.userId(),
                            existing.projectId(),
                            title == null ? "" : title,
                            existing.agentName(),
                            existing.status(),
                            existing.messageSeq(),
                            existing.goalStateJson(),
                            existing.metadataJson(),
                            existing.deletedAt(),
                            existing.createdAt(),
                            Instant.now()));
            return 1;
        } finally {
            writeLock.unlock();
        }
    }

    @Override
    public int softDelete(String threadId, String userId) {
        writeLock.lock();
        try {
            ThreadMetaRecord existing = store.get(threadId);
            if (existing == null || existing.deletedAt() != null || !Objects.equals(userId, existing.userId())) {
                return 0;
            }
            Instant now = Instant.now();
            store.put(
                    threadId,
                    new ThreadMetaRecord(
                            existing.threadId(),
                            existing.userId(),
                            existing.projectId(),
                            existing.title(),
                            existing.agentName(),
                            existing.status(),
                            existing.messageSeq(),
                            existing.goalStateJson(),
                            existing.metadataJson(),
                            now,
                            existing.createdAt(),
                            now));
            return 1;
        } finally {
            writeLock.unlock();
        }
    }
}
