package com.waker.storage.lark;

import java.time.Instant;
import java.util.Comparator;
import java.util.List;
import java.util.Locale;
import java.util.Objects;
import java.util.Optional;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.locks.ReentrantLock;

/** Thread-safe in-memory {@link LarkAutoReplyLogRepository} with bounded per-user retention. */
public final class InMemoryLarkAutoReplyLogRepository implements LarkAutoReplyLogRepository {

    private static final int MAX_LOGS_PER_USER = 500;

    private final ConcurrentHashMap<String, LarkAutoReplyLogRecord> byId = new ConcurrentHashMap<>();
    private final ReentrantLock lock = new ReentrantLock();

    @Override
    public boolean createIfAbsent(LarkAutoReplyLogRecord record) {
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
            List<LarkAutoReplyLogRecord> owned = byId.values().stream()
                    .filter(r -> r.userId().equals(record.userId()))
                    .sorted(Comparator.comparing(LarkAutoReplyLogRecord::createdAt))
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
    public Optional<LarkAutoReplyLogRecord> findByIdAndUser(String id, String userId) {
        if (id == null || userId == null) {
            return Optional.empty();
        }
        LarkAutoReplyLogRecord r = byId.get(id);
        return (r != null && r.userId().equals(userId)) ? Optional.of(r) : Optional.empty();
    }

    @Override
    public List<LarkAutoReplyLogRecord> listRecentByUser(String userId, String status, String query, int limit) {
        if (userId == null) {
            return List.of();
        }
        int safeLimit = Math.max(1, Math.min(limit, 200));
        String statusFilter = (status == null || status.isBlank() || "all".equalsIgnoreCase(status.trim()))
                ? null
                : status.trim().toLowerCase(Locale.ROOT);
        String qFilter =
                (query == null || query.isBlank()) ? null : query.trim().toLowerCase(Locale.ROOT);
        return byId.values().stream()
                .filter(r -> r.userId().equals(userId))
                .filter(r -> statusFilter == null || statusFilter.equalsIgnoreCase(r.status()))
                .filter(r -> qFilter == null || matchesQuery(r, qFilter))
                .sorted(Comparator.comparing(LarkAutoReplyLogRecord::createdAt).reversed())
                .limit(safeLimit)
                .toList();
    }

    @Override
    public long countByUserAndStatus(String userId, String status) {
        if (userId == null || status == null || status.isBlank()) {
            return 0L;
        }
        String target = status.trim();
        return byId.values().stream()
                .filter(r -> r.userId().equals(userId) && target.equalsIgnoreCase(r.status()))
                .count();
    }

    @Override
    public long countSentSince(String userId, Instant since) {
        if (userId == null || since == null) {
            return 0L;
        }
        return byId.values().stream()
                .filter(r -> r.userId().equals(userId)
                        && LarkAutoReplyLogRecord.STATUS_SENT.equalsIgnoreCase(r.status())
                        && r.updatedAt() != null
                        && !r.updatedAt().isBefore(since))
                .count();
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
            LarkAutoReplyLogRecord current = byId.get(id);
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

    private static boolean matchesQuery(LarkAutoReplyLogRecord r, String lowerQ) {
        return contains(r.incomingText(), lowerQ)
                || contains(r.replyText(), lowerQ)
                || contains(r.senderName(), lowerQ)
                || contains(r.senderOpenId(), lowerQ)
                || contains(r.chatId(), lowerQ)
                || contains(r.detail(), lowerQ);
    }

    private static boolean contains(String field, String lowerQ) {
        return field != null && field.toLowerCase(Locale.ROOT).contains(lowerQ);
    }
}
