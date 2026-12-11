package com.waker.storage.channel;

import java.time.Instant;

/**
 * Persistent one-time binding code generated via Web UI for IM {@code /connect <code>} ({@code channel_connect_codes}).
 */
public record ChannelConnectCodeRecord(
        String code,
        String ownerUserId,
        String provider,
        String metadataJson,
        Instant expiresAt,
        Instant consumedAt,
        Instant createdAt,
        Instant updatedAt) {}
