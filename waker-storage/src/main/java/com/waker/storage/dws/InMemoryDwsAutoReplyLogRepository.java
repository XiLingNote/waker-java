package com.waker.storage.dws;

import java.time.Instant;
import java.util.Comparator;
import java.util.List;
import java.util.Objects;
import java.util.Optional;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.locks.ReentrantLock;

/** Thread-safe in-memory {@link DwsAutoReplyLogRepository} with bounded per-user retention. */
public final class InMemoryDwsAutoReplyLogRepository implements DwsAutoReplyLogRepository {

    private static final int MAX_LOGS_PER_USER = 500;

    private final ConcurrentHashMap<String, DwsAutoReplyLogRecord> byId = new ConcurrentHashMap<>();
    private final ReentrantLock lock = new ReentrantLock();

    @Override
    public boolean createIfAbsent(DwsAutoReplyLogRecord record) {
        Objects.requireNonNull(record, "record must not be null");
        lock.lock();
        try {
            boolean duplicate = byId.values().stream()
                    .anyMatch(r ->
                            r.userId().equals(record.userId()) && r.eventKey().equals(record.eventKey()));
            if (duplicate || byId.containsKey(record.id())) {
                return false;
            }
            byId.put(record.id(), record);
            List<DwsAutoReplyLogRecord> owned = byId.values().stream()
                    .filter(r -> r.userId().equals(record.userId()))
                    .sorted(Comparator.comparing(DwsAutoReplyLogRecord::createdAt))
                    .toList();
            for (int i = 0; i < owned.size() - MAX_LOGS_PER_USER; i++) {
                byId.remove(owned.get(i).id());
            }
            return true;
        } finally {
            lock.unlock();
        }
    }

    @Override
    public Optional<DwsAutoReplyLogRecord> findByIdAndUser(String id, String userId) {
        if (id == null || userId == null) {
            return Optional.empty();
        }
        DwsAutoReplyLogRecord r = byId.get(id);
        return (r != null && r.userId().equals(userId)) ? Optional.of(r) : Optional.empty();
    }

    @Override
    public List<DwsAutoReplyLogRecord> listRecentByUser(String userId, int limit) {
        int safeLimit = Math.max(1, Math.min(limit, 200));
        return byId.values().stream()
                .filter(r -> r.userId().equals(userId))
                .sorted(Comparator.comparing(DwsAutoReplyLogRecord::createdAt).reversed())
                .limit(safeLimit)
                .toList();
    }

    @Override
    public int transition(
            String id,
            String userId,
            String expectedStatus,
            String nextStatus,
            String replyText,
            String detail,
            Instant now) {
        lock.lock();
        try {
            DwsAutoReplyLogRecord current = byId.get(id);
            if (current == null
                    || !current.userId().equals(userId)
                    || !current.status().equals(expectedStatus)) {
                return 0;
            }
            byId.put(id, current.withStatus(nextStatus, replyText, detail, now == null ? Instant.now() : now));
            return 1;
        } finally {
            lock.unlock();
        }
    }
}
