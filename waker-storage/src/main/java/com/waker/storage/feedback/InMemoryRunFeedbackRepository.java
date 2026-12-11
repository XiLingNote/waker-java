package com.waker.storage.feedback;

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
 * Thread-safe in-memory fallback implementation of {@link RunFeedbackRepository}.
 */
public class InMemoryRunFeedbackRepository implements RunFeedbackRepository {

    private final ConcurrentHashMap<String, RunFeedbackRecord> byId = new ConcurrentHashMap<>();
    private final ReentrantLock writeLock = new ReentrantLock();

    @Override
    public void create(RunFeedbackRecord feedback) {
        Objects.requireNonNull(feedback, "feedback must not be null");
        Objects.requireNonNull(feedback.id(), "feedback.id must not be null");

        writeLock.lock();
        try {
            if (byId.containsKey(feedback.id())) {
                throw new WakerException(ErrorCode.CONFLICT, "Feedback already exists: " + feedback.id());
            }
            Instant now = feedback.createdAt() != null ? feedback.createdAt() : Instant.now();
            Instant updated = feedback.updatedAt() != null ? feedback.updatedAt() : now;
            RunFeedbackRecord normalized = new RunFeedbackRecord(
                    feedback.id(),
                    feedback.runId(),
                    feedback.threadId(),
                    feedback.userId(),
                    feedback.messageId(),
                    feedback.rating(),
                    feedback.comment(),
                    now,
                    updated);
            byId.put(normalized.id(), normalized);
        } finally {
            writeLock.unlock();
        }
    }

    @Override
    public Optional<RunFeedbackRecord> findByThreadRunAndUser(String threadId, String runId, String userId) {
        if (threadId == null || runId == null || userId == null) {
            return Optional.empty();
        }
        return byId.values().stream()
                .filter(f -> Objects.equals(threadId, f.threadId())
                        && Objects.equals(runId, f.runId())
                        && Objects.equals(userId, f.userId()))
                .max(Comparator.comparing(
                        RunFeedbackRecord::createdAt, Comparator.nullsLast(Comparator.naturalOrder())));
    }

    @Override
    public int updateRatingAndComment(String id, int rating, String comment) {
        if (id == null) {
            return 0;
        }
        writeLock.lock();
        try {
            RunFeedbackRecord existing = byId.get(id);
            if (existing == null) {
                return 0;
            }
            byId.put(
                    id,
                    new RunFeedbackRecord(
                            existing.id(),
                            existing.runId(),
                            existing.threadId(),
                            existing.userId(),
                            existing.messageId(),
                            rating,
                            comment,
                            existing.createdAt(),
                            Instant.now()));
            return 1;
        } finally {
            writeLock.unlock();
        }
    }

    @Override
    public List<RunFeedbackRecord> listByThreadAndRun(String threadId, String runId) {
        if (threadId == null || runId == null) {
            return List.of();
        }
        return byId.values().stream()
                .filter(f -> Objects.equals(threadId, f.threadId()) && Objects.equals(runId, f.runId()))
                .sorted(Comparator.comparing(
                                RunFeedbackRecord::createdAt, Comparator.nullsLast(Comparator.naturalOrder()))
                        .reversed())
                .toList();
    }

    @Override
    public int deleteByThreadRunAndUser(String threadId, String runId, String userId) {
        if (threadId == null || runId == null || userId == null) {
            return 0;
        }
        writeLock.lock();
        try {
            List<String> targetIds = byId.values().stream()
                    .filter(f -> Objects.equals(threadId, f.threadId())
                            && Objects.equals(runId, f.runId())
                            && Objects.equals(userId, f.userId()))
                    .map(RunFeedbackRecord::id)
                    .toList();
            targetIds.forEach(byId::remove);
            return targetIds.size();
        } finally {
            writeLock.unlock();
        }
    }

    @Override
    public int deleteByIdAndUser(String id, String threadId, String runId, String userId) {
        if (id == null || threadId == null || runId == null || userId == null) {
            return 0;
        }
        writeLock.lock();
        try {
            RunFeedbackRecord existing = byId.get(id);
            if (existing == null
                    || !Objects.equals(threadId, existing.threadId())
                    || !Objects.equals(runId, existing.runId())
                    || !Objects.equals(userId, existing.userId())) {
                return 0;
            }
            byId.remove(id);
            return 1;
        } finally {
            writeLock.unlock();
        }
    }
}
