package com.waker.server.channel.policy;

import java.time.Duration;
import java.time.Instant;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

/**
 * In-memory TTL deduplication store preventing duplicate IM webhook/stream deliveries from triggering duplicate runs.
 */
public final class ChannelDedupeStore {

    private static final int MAX_ENTRIES_BEFORE_SWEEP = 4096;

    private final Duration ttl;
    private final Map<String, Instant> seen = new ConcurrentHashMap<>();

    public ChannelDedupeStore(Duration ttl) {
        this.ttl = ttl == null || ttl.isNegative() || ttl.isZero() ? Duration.ofMinutes(15) : ttl;
    }

    public ChannelDedupeStore() {
        this(Duration.ofMinutes(15));
    }

    /**
     * Atomically records a message key if unseen or expired.
     *
     * @return {@code true} if this is a fresh message that should be processed; {@code false} if duplicate.
     */
    public boolean tryClaim(String channelType, String messageId) {
        if (messageId == null || messageId.isBlank()) {
            return true;
        }
        Instant now = Instant.now();
        Instant expiresAt = now.plus(ttl);
        String key = channelType + ":" + messageId.trim();
        if (seen.size() >= MAX_ENTRIES_BEFORE_SWEEP) {
            evictExpired(now);
        }
        boolean[] claimed = {false};
        seen.compute(key, (k, existingExpiry) -> {
            if (existingExpiry == null || !existingExpiry.isAfter(now)) {
                claimed[0] = true;
                return expiresAt;
            }
            return existingExpiry;
        });
        return claimed[0];
    }

    public void evictExpired(Instant now) {
        seen.entrySet().removeIf(entry -> !entry.getValue().isAfter(now));
    }

    public int size() {
        return seen.size();
    }
}
