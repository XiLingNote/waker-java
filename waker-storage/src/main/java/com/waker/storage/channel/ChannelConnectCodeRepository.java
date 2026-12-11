package com.waker.storage.channel;

import java.time.Instant;
import java.util.Optional;

/**
 * Repository contract for one-time IM binding codes ({@code channel_connect_codes}).
 */
public interface ChannelConnectCodeRepository {

    boolean createWithinCap(
            String ownerUserId,
            String provider,
            String code,
            Instant expiresAt,
            int maxPending,
            Instant now,
            String metadataJson);

    /**
     * Atomically consumes an active, unexpired binding code for the given provider.
     */
    Optional<ChannelConnectCodeRecord> consumeCode(String provider, String code, Instant now);

    default Optional<ChannelConnectCodeRecord> consumeActive(String provider, String code, Instant now) {
        return consumeCode(provider, code, now);
    }
}
