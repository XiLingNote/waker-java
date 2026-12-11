package com.waker.runtime.state;

import io.agentscope.core.state.AgentStateStore;
import java.time.Clock;
import java.time.Instant;
import java.util.HashMap;
import java.util.LinkedHashSet;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.locks.ReentrantLock;

/**
 * Thread-safe in-memory simulation of Redis Hash/Set/CAS/TTL semantics for unit and restart-recovery testing.
 * Uses {@link ReentrantLock} without {@code synchronized}.
 */
public final class InMemoryRedisStateClient implements RedisStateClient {

    private final ReentrantLock lock = new ReentrantLock();
    private final Map<String, SessionBucket> sessions = new HashMap<>();
    private final Map<String, Set<String>> userSessionIndex = new HashMap<>();
    private final Clock clock;
    private volatile long lastRecordedTtlSeconds = -1L;

    public InMemoryRedisStateClient() {
        this(Clock.systemUTC());
    }

    public InMemoryRedisStateClient(Clock clock) {
        this.clock = clock;
    }

    public long lastRecordedTtlSeconds() {
        return lastRecordedTtlSeconds;
    }

    @Override
    public long saveSingle(String userId, String sessionId, String key, String jsonValue, long ttlSeconds) {
        return saveSingleIfVersion(userId, sessionId, key, jsonValue, AgentStateStore.UNVERSIONED, ttlSeconds);
    }

    @Override
    public long saveSingleIfVersion(
            String userId, String sessionId, String key, String jsonValue, long expectedVersion, long ttlSeconds) {
        lock.lock();
        try {
            lastRecordedTtlSeconds = Math.max(0L, ttlSeconds);
            String bucketKey = bucketKey(userId, sessionId);
            SessionBucket bucket = getActiveBucketOrNull(bucketKey);
            long currentVersion = (bucket == null) ? 0L : bucket.versions.getOrDefault(key, 0L);
            if (expectedVersion >= 0L && currentVersion != expectedVersion) {
                return -1L;
            }
            if (bucket == null) {
                bucket = new SessionBucket();
                sessions.put(bucketKey, bucket);
            }
            long nextVersion = currentVersion + 1L;
            bucket.singles.put(key, jsonValue);
            bucket.versions.put(key, nextVersion);
            bucket.refreshExpiry(clock.instant(), ttlSeconds);
            userSessionIndex.computeIfAbsent(userId, k -> new LinkedHashSet<>()).add(sessionId);
            return nextVersion;
        } finally {
            lock.unlock();
        }
    }

    @Override
    public VersionedJson getSingle(String userId, String sessionId, String key) {
        lock.lock();
        try {
            SessionBucket bucket = getActiveBucketOrNull(bucketKey(userId, sessionId));
            if (bucket == null) {
                return VersionedJson.absent();
            }
            String json = bucket.singles.get(key);
            if (json == null) {
                return VersionedJson.absent();
            }
            long version = bucket.versions.getOrDefault(key, 1L);
            return new VersionedJson(json, version);
        } finally {
            lock.unlock();
        }
    }

    @Override
    public void saveList(String userId, String sessionId, String key, String listPayloadJson, long ttlSeconds) {
        lock.lock();
        try {
            lastRecordedTtlSeconds = Math.max(0L, ttlSeconds);
            String bucketKey = bucketKey(userId, sessionId);
            SessionBucket bucket = getActiveBucketOrNull(bucketKey);
            if (bucket == null) {
                bucket = new SessionBucket();
                sessions.put(bucketKey, bucket);
            }
            bucket.lists.put(key, listPayloadJson);
            bucket.refreshExpiry(clock.instant(), ttlSeconds);
            userSessionIndex.computeIfAbsent(userId, k -> new LinkedHashSet<>()).add(sessionId);
        } finally {
            lock.unlock();
        }
    }

    @Override
    public Optional<String> getList(String userId, String sessionId, String key) {
        lock.lock();
        try {
            SessionBucket bucket = getActiveBucketOrNull(bucketKey(userId, sessionId));
            if (bucket == null) {
                return Optional.empty();
            }
            return Optional.ofNullable(bucket.lists.get(key));
        } finally {
            lock.unlock();
        }
    }

    @Override
    public boolean sessionExists(String userId, String sessionId) {
        lock.lock();
        try {
            SessionBucket bucket = getActiveBucketOrNull(bucketKey(userId, sessionId));
            return bucket != null && !bucket.isEmpty();
        } finally {
            lock.unlock();
        }
    }

    @Override
    public void deleteSession(String userId, String sessionId) {
        lock.lock();
        try {
            sessions.remove(bucketKey(userId, sessionId));
            Set<String> indexed = userSessionIndex.get(userId);
            if (indexed != null) {
                indexed.remove(sessionId);
            }
        } finally {
            lock.unlock();
        }
    }

    @Override
    public void deleteKey(String userId, String sessionId, String key) {
        lock.lock();
        try {
            String bucketKey = bucketKey(userId, sessionId);
            SessionBucket bucket = getActiveBucketOrNull(bucketKey);
            if (bucket == null) {
                return;
            }
            bucket.singles.remove(key);
            bucket.versions.remove(key);
            bucket.lists.remove(key);
            if (bucket.isEmpty()) {
                sessions.remove(bucketKey);
                Set<String> indexed = userSessionIndex.get(userId);
                if (indexed != null) {
                    indexed.remove(sessionId);
                }
            }
        } finally {
            lock.unlock();
        }
    }

    @Override
    public Set<String> listSessionIds(String userId) {
        lock.lock();
        try {
            Set<String> indexed = userSessionIndex.get(userId);
            if (indexed == null || indexed.isEmpty()) {
                return Set.of();
            }
            LinkedHashSet<String> active = new LinkedHashSet<>();
            LinkedHashSet<String> stale = new LinkedHashSet<>();
            for (String sid : indexed) {
                SessionBucket bucket = getActiveBucketOrNull(bucketKey(userId, sid));
                if (bucket != null && !bucket.isEmpty()) {
                    active.add(sid);
                } else {
                    stale.add(sid);
                }
            }
            indexed.removeAll(stale);
            return Set.copyOf(active);
        } finally {
            lock.unlock();
        }
    }

    private SessionBucket getActiveBucketOrNull(String bucketKey) {
        SessionBucket bucket = sessions.get(bucketKey);
        if (bucket == null) {
            return null;
        }
        if (bucket.expiresAt != null && !clock.instant().isBefore(bucket.expiresAt)) {
            sessions.remove(bucketKey);
            return null;
        }
        return bucket;
    }

    private static String bucketKey(String userId, String sessionId) {
        return userId + "\u0000" + sessionId;
    }

    private static final class SessionBucket {
        final Map<String, String> singles = new HashMap<>();
        final Map<String, Long> versions = new HashMap<>();
        final Map<String, String> lists = new HashMap<>();
        Instant expiresAt;

        boolean isEmpty() {
            return singles.isEmpty() && lists.isEmpty();
        }

        void refreshExpiry(Instant now, long ttlSeconds) {
            this.expiresAt = ttlSeconds > 0L ? now.plusSeconds(ttlSeconds) : null;
        }
    }
}
