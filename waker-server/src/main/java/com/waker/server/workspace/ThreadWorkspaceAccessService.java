package com.waker.server.workspace;

import com.waker.common.error.ErrorCode;
import com.waker.common.error.WakerException;
import com.waker.common.json.JsonUtils;
import com.waker.storage.thread.ThreadMetaRecord;
import com.waker.storage.thread.ThreadMetaRepository;
import java.time.Instant;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.locks.ReentrantLock;
import org.springframework.stereotype.Service;

/**
 * Coordinates per-user thread ownership checks and lazy thread metadata registration across workspace routes
 * (uploads, artifacts, shares, feedback, and project-thread associations).
 */
@Service
public final class ThreadWorkspaceAccessService {

    private final ThreadMetaRepository threadMetaRepository;
    private final WorkspaceFileStore fileStore;
    private final ConcurrentHashMap<String, ReentrantLock> provisionLocks = new ConcurrentHashMap<>();

    public ThreadWorkspaceAccessService(ThreadMetaRepository threadMetaRepository, WorkspaceFileStore fileStore) {
        this.threadMetaRepository =
                Objects.requireNonNull(threadMetaRepository, "threadMetaRepository must not be null");
        this.fileStore = Objects.requireNonNull(fileStore, "fileStore must not be null");
    }

    /**
     * Validates {@code threadId} format and ensures the thread belongs to {@code userId}.
     * If no metadata row exists yet (e.g., direct AG-UI session), provisions an owned row lazily.
     */
    public ThreadMetaRecord ensureOwnedThread(String threadId, String userId) {
        String validThreadId = validateThreadId(threadId);
        Optional<ThreadMetaRecord> existing = threadMetaRepository.findById(validThreadId);
        if (existing.isPresent()) {
            ThreadMetaRecord record = existing.get();
            if (!Objects.equals(userId, record.userId())) {
                throw new WakerException(ErrorCode.NOT_FOUND, "Thread not found: " + validThreadId);
            }
            return record;
        }

        ReentrantLock lock = provisionLocks.computeIfAbsent(validThreadId, ignored -> new ReentrantLock());
        lock.lock();
        try {
            Optional<ThreadMetaRecord> doubleChecked = threadMetaRepository.findById(validThreadId);
            if (doubleChecked.isPresent()) {
                ThreadMetaRecord record = doubleChecked.get();
                if (!Objects.equals(userId, record.userId())) {
                    throw new WakerException(ErrorCode.NOT_FOUND, "Thread not found: " + validThreadId);
                }
                return record;
            }
            Instant now = Instant.now();
            ThreadMetaRecord created = new ThreadMetaRecord(
                    validThreadId, userId, null, "", "general-assistant", "idle", 0L, "{}", "{}", null, now, now);
            try {
                threadMetaRepository.create(created);
                return created;
            } catch (RuntimeException ex) {
                Optional<ThreadMetaRecord> raced = threadMetaRepository.findById(validThreadId);
                if (raced.isPresent() && Objects.equals(userId, raced.get().userId())) {
                    return raced.get();
                }
                throw new WakerException(ErrorCode.NOT_FOUND, "Thread not found: " + validThreadId, ex);
            }
        } finally {
            lock.unlock();
        }
    }

    /**
     * Enforces ownership if a thread row already exists, without lazily creating a new row for read-only list calls.
     */
    public Optional<ThreadMetaRecord> checkReadableIfExists(String threadId, String userId) {
        String validThreadId = validateThreadId(threadId);
        Optional<ThreadMetaRecord> existing = threadMetaRepository.findById(validThreadId);
        if (existing.isPresent() && !Objects.equals(userId, existing.get().userId())) {
            throw new WakerException(ErrorCode.NOT_FOUND, "Thread not found: " + validThreadId);
        }
        return existing;
    }

    /**
     * Verifies that the thread exists and belongs to {@code userId}.
     */
    public ThreadMetaRecord requireOwnedThread(String threadId, String userId) {
        String validThreadId = validateThreadId(threadId);
        return threadMetaRepository
                .findByIdAndUser(validThreadId, userId)
                .orElseThrow(() -> new WakerException(ErrorCode.NOT_FOUND, "Thread not found: " + validThreadId));
    }

    /**
     * Creates a brand new thread owned by {@code userId} (used by share fork import).
     */
    public ThreadMetaRecord createThread(
            String userId, String title, String agentName, String projectId, Map<String, Object> metadata) {
        Instant now = Instant.now();
        String threadId = UUID.randomUUID().toString();
        String metadataJson = (metadata == null || metadata.isEmpty()) ? "{}" : JsonUtils.toJson(metadata);
        ThreadMetaRecord record = new ThreadMetaRecord(
                threadId,
                userId,
                projectId,
                title == null ? "" : title.trim(),
                (agentName == null || agentName.isBlank()) ? "general-assistant" : agentName.trim(),
                "idle",
                0L,
                "{}",
                metadataJson,
                null,
                now,
                now);
        threadMetaRepository.create(record);
        return record;
    }

    public String validateThreadId(String threadId) {
        return fileStore.sanitizeThreadId(threadId);
    }

    /**
     * Associates a thread with a project owned by {@code userId}, lazily creating the thread metadata row if absent.
     */
    public void bindProjectIfPresent(String threadId, String userId, String projectId) {
        if (threadId == null || threadId.isBlank() || userId == null || userId.isBlank()) {
            return;
        }
        ThreadMetaRecord record = ensureOwnedThread(threadId, userId);
        if (projectId != null && !projectId.isBlank() && !Objects.equals(projectId.trim(), record.projectId())) {
            threadMetaRepository.updateProjectId(record.threadId(), userId, projectId.trim());
        }
    }
}
