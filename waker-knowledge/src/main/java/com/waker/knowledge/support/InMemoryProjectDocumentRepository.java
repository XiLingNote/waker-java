package com.waker.knowledge.support;

import com.waker.common.error.ErrorCode;
import com.waker.common.error.WakerException;
import com.waker.storage.project.ProjectDocumentRecord;
import com.waker.storage.project.ProjectDocumentRepository;
import java.time.Instant;
import java.util.Comparator;
import java.util.List;
import java.util.Objects;
import java.util.Optional;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.locks.ReentrantLock;

/**
 * Thread-safe in-memory fallback implementation of {@link ProjectDocumentRepository} for standalone/no-DB execution.
 */
public class InMemoryProjectDocumentRepository implements ProjectDocumentRepository {

    private final ConcurrentHashMap<String, ProjectDocumentRecord> store = new ConcurrentHashMap<>();
    private final ReentrantLock writeLock = new ReentrantLock();

    @Override
    public void create(ProjectDocumentRecord doc) {
        Objects.requireNonNull(doc, "doc must not be null");
        Objects.requireNonNull(doc.id(), "doc.id must not be null");
        Objects.requireNonNull(doc.userId(), "doc.userId must not be null");

        writeLock.lock();
        try {
            if (store.containsKey(doc.id())) {
                throw new WakerException(ErrorCode.CONFLICT, "Project document already exists: " + doc.id());
            }
            Instant now = doc.createdAt() != null ? doc.createdAt() : Instant.now();
            Instant updated = doc.updatedAt() != null ? doc.updatedAt() : now;
            ProjectDocumentRecord normalized = new ProjectDocumentRecord(
                    doc.id(),
                    doc.projectId(),
                    doc.userId(),
                    doc.name(),
                    doc.sizeBytes(),
                    doc.sha256(),
                    doc.mimeType() == null ? "application/octet-stream" : doc.mimeType(),
                    doc.storedRelpath(),
                    doc.markdownRelpath(),
                    doc.summary(),
                    doc.sourceThreadId(),
                    doc.sourceKind(),
                    doc.sourceName(),
                    doc.trashedAt(),
                    doc.trashOriginProjectId(),
                    doc.trashOriginProjectName(),
                    now,
                    updated);
            store.put(normalized.id(), normalized);
        } finally {
            writeLock.unlock();
        }
    }

    @Override
    public Optional<ProjectDocumentRecord> findActiveByIdAndProject(String id, String projectId, String userId) {
        ProjectDocumentRecord doc = store.get(id);
        if (doc == null
                || doc.isTrashed()
                || !Objects.equals(projectId, doc.projectId())
                || !Objects.equals(userId, doc.userId())) {
            return Optional.empty();
        }
        return Optional.of(doc);
    }

    @Override
    public Optional<ProjectDocumentRecord> findActiveByProjectAndSha256(
            String projectId, String userId, String sha256) {
        return store.values().stream()
                .filter(d -> !d.isTrashed()
                        && Objects.equals(projectId, d.projectId())
                        && Objects.equals(userId, d.userId())
                        && Objects.equals(sha256, d.sha256()))
                .min(Comparator.comparing(
                        ProjectDocumentRecord::createdAt, Comparator.nullsLast(Comparator.naturalOrder())));
    }

    @Override
    public List<ProjectDocumentRecord> listActiveByProject(String projectId, String userId, int limit, int offset) {
        int safeLimit = Math.max(1, Math.min(limit, 500));
        int safeOffset = Math.max(0, offset);
        return store.values().stream()
                .filter(d -> !d.isTrashed()
                        && Objects.equals(projectId, d.projectId())
                        && Objects.equals(userId, d.userId()))
                .sorted(Comparator.comparing(
                                ProjectDocumentRecord::createdAt, Comparator.nullsLast(Comparator.naturalOrder()))
                        .reversed())
                .skip(safeOffset)
                .limit(safeLimit)
                .toList();
    }

    @Override
    public List<ProjectDocumentRecord> listActiveByUser(String userId, int limit, int offset) {
        int safeLimit = Math.max(1, Math.min(limit, 500));
        int safeOffset = Math.max(0, offset);
        return store.values().stream()
                .filter(d -> !d.isTrashed() && Objects.equals(userId, d.userId()))
                .sorted(Comparator.comparing(
                                ProjectDocumentRecord::createdAt, Comparator.nullsLast(Comparator.naturalOrder()))
                        .reversed())
                .skip(safeOffset)
                .limit(safeLimit)
                .toList();
    }

    @Override
    public int countActiveByProject(String projectId, String userId) {
        return (int) store.values().stream()
                .filter(d -> !d.isTrashed()
                        && Objects.equals(projectId, d.projectId())
                        && Objects.equals(userId, d.userId()))
                .count();
    }

    @Override
    public int updateSummary(String id, String summary) {
        writeLock.lock();
        try {
            ProjectDocumentRecord existing = store.get(id);
            if (existing == null) {
                return 0;
            }
            store.put(
                    id,
                    new ProjectDocumentRecord(
                            existing.id(),
                            existing.projectId(),
                            existing.userId(),
                            existing.name(),
                            existing.sizeBytes(),
                            existing.sha256(),
                            existing.mimeType(),
                            existing.storedRelpath(),
                            existing.markdownRelpath(),
                            summary,
                            existing.sourceThreadId(),
                            existing.sourceKind(),
                            existing.sourceName(),
                            existing.trashedAt(),
                            existing.trashOriginProjectId(),
                            existing.trashOriginProjectName(),
                            existing.createdAt(),
                            Instant.now()));
            return 1;
        } finally {
            writeLock.unlock();
        }
    }

    @Override
    public int moveToTrash(String id, String projectId, String userId, String originProjectName) {
        writeLock.lock();
        try {
            ProjectDocumentRecord existing = store.get(id);
            if (existing == null
                    || existing.isTrashed()
                    || !Objects.equals(projectId, existing.projectId())
                    || !Objects.equals(userId, existing.userId())) {
                return 0;
            }
            Instant now = Instant.now();
            store.put(
                    id,
                    new ProjectDocumentRecord(
                            existing.id(),
                            existing.projectId(),
                            existing.userId(),
                            existing.name(),
                            existing.sizeBytes(),
                            existing.sha256(),
                            existing.mimeType(),
                            existing.storedRelpath(),
                            existing.markdownRelpath(),
                            existing.summary(),
                            existing.sourceThreadId(),
                            existing.sourceKind(),
                            existing.sourceName(),
                            now,
                            projectId,
                            originProjectName,
                            existing.createdAt(),
                            now));
            return 1;
        } finally {
            writeLock.unlock();
        }
    }

    @Override
    public Optional<ProjectDocumentRecord> findTrashedByIdAndUser(String id, String userId) {
        ProjectDocumentRecord doc = store.get(id);
        if (doc == null || !doc.isTrashed() || !Objects.equals(userId, doc.userId())) {
            return Optional.empty();
        }
        return Optional.of(doc);
    }

    @Override
    public List<ProjectDocumentRecord> listTrashedByUser(String userId, int limit, int offset) {
        int safeLimit = Math.max(1, Math.min(limit, 1000));
        int safeOffset = Math.max(0, offset);
        return store.values().stream()
                .filter(d -> d.isTrashed() && Objects.equals(userId, d.userId()))
                .sorted(Comparator.comparing(
                                ProjectDocumentRecord::trashedAt, Comparator.nullsLast(Comparator.naturalOrder()))
                        .reversed())
                .skip(safeOffset)
                .limit(safeLimit)
                .toList();
    }

    @Override
    public int countTrashedByUser(String userId) {
        return (int) store.values().stream()
                .filter(d -> d.isTrashed() && Objects.equals(userId, d.userId()))
                .count();
    }

    @Override
    public int restoreFromTrash(String id, String userId, String targetProjectId) {
        writeLock.lock();
        try {
            ProjectDocumentRecord existing = store.get(id);
            if (existing == null || !existing.isTrashed() || !Objects.equals(userId, existing.userId())) {
                return 0;
            }
            store.put(
                    id,
                    new ProjectDocumentRecord(
                            existing.id(),
                            targetProjectId,
                            existing.userId(),
                            existing.name(),
                            existing.sizeBytes(),
                            existing.sha256(),
                            existing.mimeType(),
                            existing.storedRelpath(),
                            existing.markdownRelpath(),
                            existing.summary(),
                            existing.sourceThreadId(),
                            existing.sourceKind(),
                            existing.sourceName(),
                            null,
                            null,
                            null,
                            existing.createdAt(),
                            Instant.now()));
            return 1;
        } finally {
            writeLock.unlock();
        }
    }

    @Override
    public List<ProjectDocumentRecord> listExpiredTrashed(String userId, Instant cutoff) {
        return store.values().stream()
                .filter(d -> d.isTrashed()
                        && Objects.equals(userId, d.userId())
                        && d.trashedAt().isBefore(cutoff))
                .toList();
    }

    @Override
    public int deleteHardByIdAndUser(String id, String userId) {
        writeLock.lock();
        try {
            ProjectDocumentRecord existing = store.get(id);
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
    public long countReferencesToStoredPath(String storedRelpath) {
        return store.values().stream()
                .filter(d -> Objects.equals(storedRelpath, d.storedRelpath()))
                .count();
    }
}
