package com.waker.storage.channel;

import java.time.Instant;

/**
 * Persistent record for a user-owned IM channel account connection ({@code channel_connections}).
 */
public record ChannelConnectionRecord(
        String id,
        String ownerUserId,
        String provider,
        String status,
        String externalAccountId,
        String externalAccountName,
        String workspaceId,
        String workspaceName,
        String scopesJson,
        String metadataJson,
        Instant createdAt,
        Instant updatedAt) {}
