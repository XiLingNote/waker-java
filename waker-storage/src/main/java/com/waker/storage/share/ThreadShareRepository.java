package com.waker.storage.share;

import java.time.Instant;
import java.util.List;
import java.util.Optional;

/**
 * Repository contract for thread share snapshots ({@code thread_shares}).
 */
public interface ThreadShareRepository {

    void create(ThreadShareRecord share);

    int countActive(String threadId, String userId, Instant now);

    List<ThreadShareRecord> listOwned(String threadId, String userId);

    Optional<ThreadShareRecord> findActiveByToken(String shareToken, Instant now);

    int revoke(String threadId, String shareId, String userId);
}
