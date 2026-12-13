package com.waker.storage.lark;

import java.time.Instant;
import java.util.List;
import java.util.Optional;

public interface LarkAutoReplyLogRepository {

    /** Atomically inserts the log unless {@code (userId, eventKey)} already exists; returns {@code true} if created. */
    boolean createIfAbsent(LarkAutoReplyLogRecord record);

    Optional<LarkAutoReplyLogRecord> findByIdAndUser(String id, String userId);

    /**
     * Lists recent logs for {@code userId}, optionally filtered by {@code status} and case-insensitive keyword
     * {@code query} (matching incoming text, reply text, sender name, chat ID, or detail).
     */
    List<LarkAutoReplyLogRecord> listRecentByUser(String userId, String status, String query, int limit);

    default List<LarkAutoReplyLogRecord> listRecentByUser(String userId, int limit) {
        return listRecentByUser(userId, null, null, limit);
    }

    long countByUserAndStatus(String userId, String status);

    long countSentSince(String userId, Instant since);

    /** CAS status transition; returns number of updated rows (0 when {@code expectedStatus} no longer matches). */
    int transition(
            String id,
            String userId,
            String expectedStatus,
            String nextStatus,
            String replyText,
            String detail,
            Instant now);
}
