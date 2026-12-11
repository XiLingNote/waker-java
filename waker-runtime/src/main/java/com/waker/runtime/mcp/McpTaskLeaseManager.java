package com.waker.runtime.mcp;

import com.waker.common.error.ErrorCode;
import com.waker.common.error.WakerException;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.locks.ReentrantLock;
import java.util.function.Consumer;
import java.util.function.Function;

/**
 * Task/session-scoped MCP client lease manager using reference counting and {@link ReentrantLock}
 * (virtual-thread safe, no {@code synchronized}). Tracks active leases, handles renewals, expires
 * stale leases, and determines idle pool eviction eligibility.
 */
public final class McpTaskLeaseManager {

    public static final Duration DEFAULT_LEASE_TTL = Duration.ofMinutes(5);

    private final ConcurrentHashMap<String, PoolLeaseState> poolStates = new ConcurrentHashMap<>();
    private final ConcurrentHashMap<String, String> leaseToPoolKey = new ConcurrentHashMap<>();
    private final Clock clock;
    private final Duration defaultLeaseTtl;

    public McpTaskLeaseManager() {
        this(Clock.systemUTC(), DEFAULT_LEASE_TTL);
    }

    public McpTaskLeaseManager(Clock clock, Duration defaultLeaseTtl) {
        this.clock = Objects.requireNonNull(clock, "clock must not be null");
        if (defaultLeaseTtl == null || defaultLeaseTtl.isNegative() || defaultLeaseTtl.isZero()) {
            throw new WakerException(ErrorCode.INVALID_ARGUMENT, "defaultLeaseTtl must be positive");
        }
        this.defaultLeaseTtl = defaultLeaseTtl;
    }

    public McpLease acquireLease(String poolKey, String taskOrSessionId) {
        return acquireLease(poolKey, taskOrSessionId, defaultLeaseTtl);
    }

    /**
     * Acquire a reference-counted lease for {@code poolKey} bound to {@code taskOrSessionId}.
     */
    public McpLease acquireLease(String poolKey, String taskOrSessionId, Duration ttl) {
        String normalizedPoolKey = requireNonBlank(poolKey, "poolKey");
        String normalizedTaskId = requireNonBlank(taskOrSessionId, "taskOrSessionId");
        Duration effectiveTtl = ttl == null ? defaultLeaseTtl : ttl;
        if (effectiveTtl.isNegative() || effectiveTtl.isZero()) {
            throw new WakerException(ErrorCode.INVALID_ARGUMENT, "Lease ttl must be positive");
        }

        PoolLeaseState state = poolStates.computeIfAbsent(normalizedPoolKey, ignored -> new PoolLeaseState());
        state.lock.lock();
        try {
            Instant now = clock.instant();
            purgeExpiredLocked(state, now);
            String leaseId = UUID.randomUUID().toString();
            Instant expiresAt = now.plus(effectiveTtl);
            ActiveLease record = new ActiveLease(leaseId, normalizedPoolKey, normalizedTaskId, now, expiresAt);
            state.activeLeases.put(leaseId, record);
            state.lastReleasedAt = null;
            leaseToPoolKey.put(leaseId, normalizedPoolKey);
            return new McpLease(leaseId, normalizedPoolKey, normalizedTaskId, now, expiresAt);
        } finally {
            state.lock.unlock();
        }
    }

    /**
     * Release a lease by ID (idempotent). Decrements active reference count and records release timestamp
     * when active references drop to zero.
     */
    public boolean releaseLease(String leaseId) {
        if (leaseId == null || leaseId.isBlank()) {
            return false;
        }
        String poolKey = leaseToPoolKey.remove(leaseId);
        if (poolKey == null) {
            return false;
        }
        PoolLeaseState state = poolStates.get(poolKey);
        if (state == null) {
            return false;
        }
        state.lock.lock();
        try {
            ActiveLease removed = state.activeLeases.remove(leaseId);
            if (removed == null) {
                return false;
            }
            if (state.activeLeases.isEmpty()) {
                state.lastReleasedAt = clock.instant();
            }
            return true;
        } finally {
            state.lock.unlock();
        }
    }

    /**
     * Renew an active, unexpired lease.
     */
    public boolean renewLease(String leaseId, Duration ttl) {
        if (leaseId == null || leaseId.isBlank() || ttl == null || ttl.isNegative() || ttl.isZero()) {
            return false;
        }
        String poolKey = leaseToPoolKey.get(leaseId);
        if (poolKey == null) {
            return false;
        }
        PoolLeaseState state = poolStates.get(poolKey);
        if (state == null) {
            return false;
        }
        state.lock.lock();
        try {
            Instant now = clock.instant();
            purgeExpiredLocked(state, now);
            ActiveLease existing = state.activeLeases.get(leaseId);
            if (existing == null) {
                return false;
            }
            state.activeLeases.put(
                    leaseId,
                    new ActiveLease(
                            existing.leaseId,
                            existing.poolKey,
                            existing.taskOrSessionId,
                            existing.acquiredAt,
                            now.plus(ttl)));
            return true;
        } finally {
            state.lock.unlock();
        }
    }

    /**
     * Release all active leases owned by the specified task or session ID.
     */
    public int releaseTaskLeases(String taskOrSessionId) {
        if (taskOrSessionId == null || taskOrSessionId.isBlank()) {
            return 0;
        }
        String targetTaskId = taskOrSessionId.trim();
        int releasedCount = 0;
        for (Map.Entry<String, PoolLeaseState> entry : poolStates.entrySet()) {
            PoolLeaseState state = entry.getValue();
            state.lock.lock();
            try {
                Instant now = clock.instant();
                List<String> matchingIds = new ArrayList<>();
                for (ActiveLease lease : state.activeLeases.values()) {
                    if (lease.taskOrSessionId.equals(targetTaskId)) {
                        matchingIds.add(lease.leaseId);
                    }
                }
                for (String id : matchingIds) {
                    state.activeLeases.remove(id);
                    leaseToPoolKey.remove(id);
                    releasedCount++;
                }
                if (!matchingIds.isEmpty() && state.activeLeases.isEmpty()) {
                    state.lastReleasedAt = now;
                }
            } finally {
                state.lock.unlock();
            }
        }
        return releasedCount;
    }

    /**
     * Purge all expired leases across all pool keys and return how many expired leases were removed.
     */
    public int purgeExpiredLeases() {
        Instant now = clock.instant();
        int removed = 0;
        for (PoolLeaseState state : poolStates.values()) {
            state.lock.lock();
            try {
                removed += purgeExpiredLocked(state, now);
            } finally {
                state.lock.unlock();
            }
        }
        return removed;
    }

    /**
     * Purge expired leases and notify {@code onIdleEvict} for pool keys whose active reference count is zero
     * and idle period meets or exceeds {@code idleTtl}.
     */
    public int cleanupIdleAndExpired(
            Duration defaultIdleTtl, Function<String, Duration> perKeyIdleTtlResolver, Consumer<String> onIdleEvict) {
        Objects.requireNonNull(defaultIdleTtl, "defaultIdleTtl must not be null");
        Objects.requireNonNull(onIdleEvict, "onIdleEvict must not be null");
        Instant now = clock.instant();
        List<String> keysToEvict = new ArrayList<>();
        for (Map.Entry<String, PoolLeaseState> entry : poolStates.entrySet()) {
            String poolKey = entry.getKey();
            Duration effectiveIdleTtl = perKeyIdleTtlResolver == null
                    ? defaultIdleTtl
                    : Objects.requireNonNullElse(perKeyIdleTtlResolver.apply(poolKey), defaultIdleTtl);
            PoolLeaseState state = entry.getValue();
            state.lock.lock();
            try {
                purgeExpiredLocked(state, now);
                if (state.activeLeases.isEmpty()
                        && state.lastReleasedAt != null
                        && !state.lastReleasedAt.plus(effectiveIdleTtl).isAfter(now)) {
                    keysToEvict.add(poolKey);
                }
            } finally {
                state.lock.unlock();
            }
        }

        int evicted = 0;
        for (String key : keysToEvict) {
            onIdleEvict.accept(key);
            evicted++;
        }
        return evicted;
    }

    /**
     * Check whether {@code poolKey} currently has zero active (unexpired) leases and has been idle
     * for at least {@code idleTtl}. Intended for coordinated eviction while holding the pool key lock.
     */
    public boolean isIdleEligible(String poolKey, Duration idleTtl) {
        if (poolKey == null || idleTtl == null || idleTtl.isNegative()) {
            return false;
        }
        PoolLeaseState state = poolStates.get(poolKey);
        if (state == null) {
            return true;
        }
        state.lock.lock();
        try {
            Instant now = clock.instant();
            purgeExpiredLocked(state, now);
            if (!state.activeLeases.isEmpty()) {
                return false;
            }
            return state.lastReleasedAt != null
                    && !state.lastReleasedAt.plus(idleTtl).isAfter(now);
        } finally {
            state.lock.unlock();
        }
    }

    /**
     * Remove lease tracking state for an evicted/closed pool key when no active leases remain.
     */
    public boolean removePoolEntryIfUnused(String poolKey) {
        PoolLeaseState state = poolStates.get(poolKey);
        if (state == null) {
            return true;
        }
        state.lock.lock();
        try {
            purgeExpiredLocked(state, clock.instant());
            if (state.activeLeases.isEmpty()) {
                poolStates.remove(poolKey, state);
                return true;
            }
            return false;
        } finally {
            state.lock.unlock();
        }
    }

    /**
     * Touch or initialize idle tracking for a newly created/used pool key without an explicit long-lived lease.
     */
    public void recordImmediateUse(String poolKey) {
        String normalized = requireNonBlank(poolKey, "poolKey");
        PoolLeaseState state = poolStates.computeIfAbsent(normalized, ignored -> new PoolLeaseState());
        state.lock.lock();
        try {
            if (state.activeLeases.isEmpty()) {
                state.lastReleasedAt = clock.instant();
            }
        } finally {
            state.lock.unlock();
        }
    }

    public int activeLeaseCount(String poolKey) {
        if (poolKey == null || poolKey.isBlank()) {
            return 0;
        }
        PoolLeaseState state = poolStates.get(poolKey.trim());
        if (state == null) {
            return 0;
        }
        state.lock.lock();
        try {
            purgeExpiredLocked(state, clock.instant());
            return state.activeLeases.size();
        } finally {
            state.lock.unlock();
        }
    }

    public int totalActiveLeases() {
        purgeExpiredLeases();
        int total = 0;
        for (PoolLeaseState state : poolStates.values()) {
            state.lock.lock();
            try {
                total += state.activeLeases.size();
            } finally {
                state.lock.unlock();
            }
        }
        return total;
    }

    public Set<String> trackedPoolKeys() {
        return Set.copyOf(poolStates.keySet());
    }

    private int purgeExpiredLocked(PoolLeaseState state, Instant now) {
        if (state.activeLeases.isEmpty()) {
            return 0;
        }
        List<String> expiredIds = new ArrayList<>();
        Instant latestExpiry = null;
        for (ActiveLease lease : state.activeLeases.values()) {
            if (!lease.expiresAt.isAfter(now)) {
                expiredIds.add(lease.leaseId);
                if (latestExpiry == null || lease.expiresAt.isAfter(latestExpiry)) {
                    latestExpiry = lease.expiresAt;
                }
            }
        }
        for (String expiredId : expiredIds) {
            state.activeLeases.remove(expiredId);
            leaseToPoolKey.remove(expiredId);
        }
        if (!expiredIds.isEmpty() && state.activeLeases.isEmpty() && state.lastReleasedAt == null) {
            state.lastReleasedAt = latestExpiry != null ? latestExpiry : now;
        }
        return expiredIds.size();
    }

    private static String requireNonBlank(String value, String fieldName) {
        if (value == null || value.isBlank()) {
            throw new WakerException(ErrorCode.INVALID_ARGUMENT, fieldName + " must not be blank");
        }
        return value.trim();
    }

    private static final class PoolLeaseState {
        final ReentrantLock lock = new ReentrantLock();
        final Map<String, ActiveLease> activeLeases = new LinkedHashMap<>();
        Instant lastReleasedAt;
    }

    private record ActiveLease(
            String leaseId, String poolKey, String taskOrSessionId, Instant acquiredAt, Instant expiresAt) {}

    /**
     * Auto-closeable lease handle returned to tasks/sessions.
     */
    public final class McpLease implements AutoCloseable {

        private final String leaseId;
        private final String poolKey;
        private final String taskOrSessionId;
        private final Instant acquiredAt;
        private final Instant expiresAt;

        private McpLease(
                String leaseId, String poolKey, String taskOrSessionId, Instant acquiredAt, Instant expiresAt) {
            this.leaseId = leaseId;
            this.poolKey = poolKey;
            this.taskOrSessionId = taskOrSessionId;
            this.acquiredAt = acquiredAt;
            this.expiresAt = expiresAt;
        }

        public String leaseId() {
            return leaseId;
        }

        public String poolKey() {
            return poolKey;
        }

        public String taskOrSessionId() {
            return taskOrSessionId;
        }

        public Instant acquiredAt() {
            return acquiredAt;
        }

        public Instant expiresAt() {
            return expiresAt;
        }

        public boolean isActive() {
            return leaseToPoolKey.containsKey(leaseId);
        }

        public boolean renew(Duration ttl) {
            return renewLease(leaseId, ttl);
        }

        public boolean release() {
            return releaseLease(leaseId);
        }

        @Override
        public void close() {
            releaseLease(leaseId);
        }
    }
}
