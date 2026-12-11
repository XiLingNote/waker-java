package com.waker.storage.channel;

import java.time.Instant;

/**
 * Persistent runtime configuration for an IM channel provider ({@code channel_runtime_configs}).
 */
public record ChannelRuntimeConfigRecord(
        String provider, boolean enabled, String configJson, long version, Instant createdAt, Instant updatedAt) {}
