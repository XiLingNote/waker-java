package com.waker.storage.channel;

import java.util.List;
import java.util.Optional;

/**
 * Repository contract for IM channel runtime configurations ({@code channel_runtime_configs}),
 * supporting optimistic version updates and optional field-level secret encryption.
 */
public interface ChannelRuntimeConfigRepository {

    ChannelRuntimeConfigRecord save(String provider, boolean enabled, String configJson);

    /**
     * Optimistic-locking save: inserts with {@code version=1} when {@code expectedVersion == 0} and no row exists,
     * or updates only when {@code version == expectedVersion}. Returns empty on version conflict.
     */
    Optional<ChannelRuntimeConfigRecord> saveIfVersion(
            String provider, boolean enabled, String configJson, long expectedVersion);

    Optional<ChannelRuntimeConfigRecord> findByProvider(String provider);

    List<ChannelRuntimeConfigRecord> listAll();

    int deleteByProvider(String provider);
}
