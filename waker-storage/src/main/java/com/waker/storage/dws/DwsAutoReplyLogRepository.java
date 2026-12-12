package com.waker.storage.dws;

import java.time.Instant;
import java.util.List;
import java.util.Optional;

public interface DwsAutoReplyLogRepository {

    /** Atomically inserts the log unless {@code (userId, eventKey)} already exists; returns {@code true} if created. */
    boolean createIfAbsent(DwsAutoReplyLogRecord record);

    Optional<DwsAutoReplyLogRecord> findByIdAndUser(String id, String userId);

    List<DwsAutoReplyLogRecord> listRecentByUser(String userId, int limit);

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
