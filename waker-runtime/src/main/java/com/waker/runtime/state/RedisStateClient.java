package com.waker.runtime.state;

import java.util.Optional;
import java.util.Set;

/**
 * Low-level key-value persistence contract backing {@link RedisAgentStateStore}.
 * Abstracts Redis atomic CAS/TTL/index operations so production code uses {@code StringRedisTemplate} with Lua
 * scripts while unit and restart-recovery tests can plug in a deterministic in-memory implementation.
 */
public interface RedisStateClient {

    /**
     * Unconditionally save a single JSON state payload for {@code (userId, sessionId, key)},
     * incrementing the key version by 1 and refreshing TTL when {@code ttlSeconds > 0}.
     *
     * @return the new version ({@code >= 1})
     */
    long saveSingle(String userId, String sessionId, String key, String jsonValue, long ttlSeconds);

    /**
     * Atomically check {@code expectedVersion} and save a single JSON state payload.
     * <ul>
     *   <li>If {@code expectedVersion == -1L} ({@code AgentStateStore.UNVERSIONED}), performs an unconditional save
     *       and returns the incremented version ({@code >= 1}).</li>
     *   <li>If {@code expectedVersion >= 0} and matches the stored version ({@code 0L} when absent), saves the payload,
     *       increments version to {@code expectedVersion + 1}, refreshes TTL, and returns the new version.</li>
     *   <li>Otherwise leaves state unchanged and returns {@code -1L}.</li>
     * </ul>
     */
    long saveSingleIfVersion(
            String userId, String sessionId, String key, String jsonValue, long expectedVersion, long ttlSeconds);

    /**
     * Atomically fetch a single JSON state payload together with its current version.
     * Returns {@link VersionedJson#absent()} ({@code json == null, version == 0L}) when not found.
     */
    VersionedJson getSingle(String userId, String sessionId, String key);

    /**
     * Save a serialized list payload (JSON array of encoded element strings) and refresh TTL when {@code ttlSeconds > 0}.
     */
    void saveList(String userId, String sessionId, String key, String listPayloadJson, long ttlSeconds);

    /**
     * Retrieve a previously stored serialized list payload.
     */
    Optional<String> getList(String userId, String sessionId, String key);

    /**
     * Check whether any state currently exists for {@code (userId, sessionId)}.
     */
    boolean sessionExists(String userId, String sessionId);

    /**
     * Delete all state associated with {@code (userId, sessionId)} and remove it from the user's session index.
     */
    void deleteSession(String userId, String sessionId);

    /**
     * Delete a single key within {@code (userId, sessionId)} and clean up the session index if the session becomes empty.
     */
    void deleteKey(String userId, String sessionId, String key);

    /**
     * List all active session IDs indexed under {@code userId} without scanning the global Redis keyspace.
     */
    Set<String> listSessionIds(String userId);

    /**
     * Atomic snapshot of a serialized JSON value and its monotonic optimistic-locking version.
     */
    record VersionedJson(String json, long version) {

        private static final VersionedJson ABSENT = new VersionedJson(null, 0L);

        public static VersionedJson absent() {
            return ABSENT;
        }

        public boolean isPresent() {
            return json != null;
        }
    }
}
