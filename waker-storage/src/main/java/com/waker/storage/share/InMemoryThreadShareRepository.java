package com.waker.storage.share;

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
 * Thread-safe in-memory fallback implementation of {@link ThreadShareRepository}.
 */
public class InMemoryThreadShareRepository implements ThreadShareRepository {

    private final ConcurrentHashMap<String, ThreadShareRecord> byId = new ConcurrentHashMap<>();
    private final ConcurrentHashMap<String, String> idByToken = new ConcurrentHashMap<>();
    private final ReentrantLock writeLock = new ReentrantLock();

    @Override
    public void create(ThreadShareRecord share) {
        Objects.requireNonNull(share, "share must not be null");
        Objects.requireNonNull(share.id(), "share.id must not be null");
        Objects.requireNonNull(share.shareToken(), "share.shareToken must not be null");
        Objects.requireNonNull(share.expiresAt(), "share.expiresAt must not be null");

        writeLock.lock();
        try {
            if (byId.containsKey(share.id()) || idByToken.containsKey(share.shareToken())) {
                throw new WakerException(ErrorCode.CONFLICT, "Thread share already exists: " + share.id());
            }
            Instant now = share.createdAt() != null ? share.createdAt() : Instant.now();
            Instant updated = share.updatedAt() != null ? share.updatedAt() : now;
            ThreadShareRecord normalized = new ThreadShareRecord(
                    share.id(),
                    share.shareToken(),
                    share.threadId(),
                    share.userId(),
                    share.checkpointId(),
                    share.seqNo(),
                    share.snapshotJson() == null ? "{}" : share.snapshotJson(),
                    share.artifactsJson() == null ? "[]" : share.artifactsJson(),
                    share.expiresAt(),
                    share.revokedAt(),
                    now,
                    updated);
            byId.put(normalized.id(), normalized);
            idByToken.put(normalized.shareToken(), normalized.id());
        } finally {
            writeLock.unlock();
        }
    }

    @Override
    public int countActive(String threadId, String userId, Instant now) {
        if (threadId == null || userId == null || now == null) {
            return 0;
        }
        return (int) byId.values().stream()
                .filter(s ->
                        Objects.equals(threadId, s.threadId()) && Objects.equals(userId, s.userId()) && s.isActive(now))
                .count();
    }

    @Override
    public List<ThreadShareRecord> listOwned(String threadId, String userId) {
        if (threadId == null || userId == null) {
            return List.of();
        }
        return byId.values().stream()
                .filter(s -> Objects.equals(threadId, s.threadId())
                        && Objects.equals(userId, s.userId())
                        && s.revokedAt() == null)
                .sorted(Comparator.comparing(
                                ThreadShareRecord::createdAt, Comparator.nullsLast(Comparator.naturalOrder()))
                        .reversed())
                .toList();
    }

    @Override
    public Optional<ThreadShareRecord> findActiveByToken(String shareToken, Instant now) {
        if (shareToken == null || shareToken.isBlank() || now == null) {
            return Optional.empty();
        }
        String id = idByToken.get(shareToken);
        if (id == null) {
            return Optional.empty();
        }
        ThreadShareRecord record = byId.get(id);
        if (record == null || !record.isActive(now)) {
            return Optional.empty();
        }
        return Optional.of(record);
    }

    @Override
    public int revoke(String threadId, String shareId, String userId) {
        if (threadId == null || shareId == null || userId == null) {
            return 0;
        }
        writeLock.lock();
        try {
            ThreadShareRecord existing = byId.get(shareId);
            if (existing == null
                    || !Objects.equals(threadId, existing.threadId())
                    || !Objects.equals(userId, existing.userId())
                    || existing.revokedAt() != null) {
                return 0;
            }
            Instant now = Instant.now();
            byId.put(
                    shareId,
                    new ThreadShareRecord(
                            existing.id(),
                            existing.shareToken(),
                            existing.threadId(),
                            existing.userId(),
                            existing.checkpointId(),
                            existing.seqNo(),
                            existing.snapshotJson(),
                            existing.artifactsJson(),
                            existing.expiresAt(),
                            now,
                            existing.createdAt(),
                            now));
            return 1;
        } finally {
            writeLock.unlock();
        }
    }
}
