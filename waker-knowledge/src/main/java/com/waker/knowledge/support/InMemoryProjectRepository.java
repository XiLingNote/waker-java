package com.waker.knowledge.support;

import com.waker.common.error.ErrorCode;
import com.waker.common.error.WakerException;
import com.waker.storage.project.ProjectRecord;
import com.waker.storage.project.ProjectRepository;
import java.time.Instant;
import java.util.Comparator;
import java.util.List;
import java.util.Objects;
import java.util.Optional;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.locks.ReentrantLock;

/**
 * Thread-safe in-memory fallback implementation of {@link ProjectRepository} for standalone/no-DB execution.
 */
public class InMemoryProjectRepository implements ProjectRepository {

    private final ConcurrentHashMap<String, ProjectRecord> store = new ConcurrentHashMap<>();
    private final ReentrantLock writeLock = new ReentrantLock();

    @Override
    public void create(ProjectRecord project) {
        Objects.requireNonNull(project, "project must not be null");
        Objects.requireNonNull(project.id(), "project.id must not be null");
        Objects.requireNonNull(project.userId(), "project.userId must not be null");

        writeLock.lock();
        try {
            if (store.containsKey(project.id())) {
                throw new WakerException(ErrorCode.CONFLICT, "Project already exists: " + project.id());
            }
            Instant now = project.createdAt() != null ? project.createdAt() : Instant.now();
            Instant updated = project.updatedAt() != null ? project.updatedAt() : now;
            ProjectRecord normalized = new ProjectRecord(
                    project.id(),
                    project.userId(),
                    project.name(),
                    project.description() == null ? "" : project.description(),
                    project.instructions() == null ? "" : project.instructions(),
                    project.archived(),
                    project.memoryEnabled(),
                    project.metadataJson() == null ? "{}" : project.metadataJson(),
                    now,
                    updated);
            store.put(normalized.id(), normalized);
        } finally {
            writeLock.unlock();
        }
    }

    @Override
    public Optional<ProjectRecord> findById(String id) {
        if (id == null) {
            return Optional.empty();
        }
        return Optional.ofNullable(store.get(id));
    }

    @Override
    public Optional<ProjectRecord> findByIdAndUser(String id, String userId) {
        if (id == null || userId == null) {
            return Optional.empty();
        }
        ProjectRecord record = store.get(id);
        if (record == null || !Objects.equals(userId, record.userId())) {
            return Optional.empty();
        }
        return Optional.of(record);
    }

    @Override
    public List<ProjectRecord> listByUser(String userId, Boolean archivedFilter) {
        return store.values().stream()
                .filter(p -> Objects.equals(userId, p.userId()))
                .filter(p -> archivedFilter == null || p.archived() == archivedFilter)
                .sorted(Comparator.comparing(ProjectRecord::updatedAt, Comparator.nullsLast(Comparator.naturalOrder()))
                        .reversed())
                .toList();
    }

    @Override
    public int update(
            String id, String userId, String name, String description, String instructions, String metadataJson) {
        writeLock.lock();
        try {
            ProjectRecord existing = store.get(id);
            if (existing == null || !Objects.equals(userId, existing.userId())) {
                return 0;
            }
            store.put(
                    id,
                    new ProjectRecord(
                            existing.id(),
                            existing.userId(),
                            name,
                            description == null ? "" : description,
                            instructions == null ? "" : instructions,
                            existing.archived(),
                            existing.memoryEnabled(),
                            metadataJson == null ? "{}" : metadataJson,
                            existing.createdAt(),
                            Instant.now()));
            return 1;
        } finally {
            writeLock.unlock();
        }
    }

    @Override
    public int updateArchived(String id, String userId, boolean archived) {
        writeLock.lock();
        try {
            ProjectRecord existing = store.get(id);
            if (existing == null || !Objects.equals(userId, existing.userId())) {
                return 0;
            }
            store.put(
                    id,
                    new ProjectRecord(
                            existing.id(),
                            existing.userId(),
                            existing.name(),
                            existing.description(),
                            existing.instructions(),
                            archived,
                            existing.memoryEnabled(),
                            existing.metadataJson(),
                            existing.createdAt(),
                            Instant.now()));
            return 1;
        } finally {
            writeLock.unlock();
        }
    }

    @Override
    public int updateMemoryEnabled(String id, String userId, boolean memoryEnabled) {
        writeLock.lock();
        try {
            ProjectRecord existing = store.get(id);
            if (existing == null || !Objects.equals(userId, existing.userId())) {
                return 0;
            }
            store.put(
                    id,
                    new ProjectRecord(
                            existing.id(),
                            existing.userId(),
                            existing.name(),
                            existing.description(),
                            existing.instructions(),
                            existing.archived(),
                            memoryEnabled,
                            existing.metadataJson(),
                            existing.createdAt(),
                            Instant.now()));
            return 1;
        } finally {
            writeLock.unlock();
        }
    }

    @Override
    public int updateInstructions(String id, String userId, String instructions) {
        writeLock.lock();
        try {
            ProjectRecord existing = store.get(id);
            if (existing == null || !Objects.equals(userId, existing.userId())) {
                return 0;
            }
            store.put(
                    id,
                    new ProjectRecord(
                            existing.id(),
                            existing.userId(),
                            existing.name(),
                            existing.description(),
                            instructions == null ? "" : instructions,
                            existing.archived(),
                            existing.memoryEnabled(),
                            existing.metadataJson(),
                            existing.createdAt(),
                            Instant.now()));
            return 1;
        } finally {
            writeLock.unlock();
        }
    }

    @Override
    public int delete(String id, String userId) {
        writeLock.lock();
        try {
            ProjectRecord existing = store.get(id);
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
