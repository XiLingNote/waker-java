package com.waker.runtime.cluster;

import java.lang.management.ManagementFactory;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.Objects;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.locks.ReentrantLock;

/**
 * Virtual-thread-safe in-process {@link ClusterLeaseCoordinator} backed by {@link ConcurrentHashMap}
 * and {@link ReentrantLock} (zero {@code synchronized}).
 *
 * <p>Supports deterministic multi-node simulation in unit tests by sharing a {@link LeaseTable} across
 * multiple coordinator instances with distinct {@code nodeId}s.
 */
public final class LocalClusterLeaseCoordinator implements ClusterLeaseCoordinator {

    private final String nodeId;
    private final Clock clock;
    private final LeaseTable table;

    public LocalClusterLeaseCoordinator() {
        this(generateDefaultNodeId(), Clock.systemUTC(), new LeaseTable());
    }

    public LocalClusterLeaseCoordinator(String nodeId, Clock clock, LeaseTable sharedTable) {
        if (nodeId == null || nodeId.isBlank()) {
            throw new IllegalArgumentException("nodeId must not be blank");
        }
        this.nodeId = nodeId.trim();
        this.clock = Objects.requireNonNull(clock, "clock must not be null");
        this.table = Objects.requireNonNull(sharedTable, "sharedTable must not be null");
    }

    public static String generateDefaultNodeId() {
        String runtimeName = "waker";
        try {
            String jvm = ManagementFactory.getRuntimeMXBean().getName();
            if (jvm != null && !jvm.isBlank()) {
                runtimeName = jvm.replaceAll("[^A-Za-z0-9._-]", "_");
            }
        } catch (Exception ignored) {
            // Fall back to default prefix in restricted environments
        }
        return runtimeName + "-" + UUID.randomUUID().toString().substring(0, 8);
    }

    @Override
    public String nodeId() {
        return nodeId;
    }

    @Override
    public String mode() {
        return "local";
    }

    @Override
    public boolean tryAcquireOrRenewLease(String leaseKey, Duration ttl) {
        String validKey = validateKey(leaseKey);
        long ttlMillis = validateTtlMillis(ttl);
        Instant now = clock.instant();
        Instant expiresAt = now.plusMillis(ttlMillis);
        return table.tryAcquireOrRenew(validKey, nodeId, now, expiresAt);
    }

    @Override
    public boolean releaseLease(String leaseKey) {
        String validKey = validateKey(leaseKey);
        return table.releaseIfOwner(validKey, nodeId, clock.instant());
    }

    static String validateKey(String leaseKey) {
        if (leaseKey == null || leaseKey.isBlank()) {
            throw new IllegalArgumentException("leaseKey must not be blank");
        }
        return leaseKey.trim();
    }

    static long validateTtlMillis(Duration ttl) {
        Objects.requireNonNull(ttl, "ttl must not be null");
        long millis = ttl.toMillis();
        if (millis <= 0L) {
            throw new IllegalArgumentException("ttl must be positive");
        }
        return millis;
    }

    /**
     * Thread-safe lease state holder using {@link ReentrantLock} to avoid pinning JDK 21 virtual threads.
     */
    public static final class LeaseTable {

        private final ConcurrentHashMap<String, LeaseEntry> entries = new ConcurrentHashMap<>();
        private final ReentrantLock lock = new ReentrantLock();

        boolean tryAcquireOrRenew(String key, String candidateNodeId, Instant now, Instant newExpiresAt) {
            lock.lock();
            try {
                LeaseEntry existing = entries.get(key);
                if (existing == null
                        || !existing.expiresAt().isAfter(now)
                        || existing.owner().equals(candidateNodeId)) {
                    entries.put(key, new LeaseEntry(candidateNodeId, newExpiresAt));
                    return true;
                }
                return false;
            } finally {
                lock.unlock();
            }
        }

        boolean releaseIfOwner(String key, String candidateNodeId, Instant now) {
            lock.lock();
            try {
                LeaseEntry existing = entries.get(key);
                if (existing == null) {
                    return false;
                }
                if (!existing.expiresAt().isAfter(now)) {
                    entries.remove(key);
                    return false;
                }
                if (existing.owner().equals(candidateNodeId)) {
                    entries.remove(key);
                    return true;
                }
                return false;
            } finally {
                lock.unlock();
            }
        }
    }

    private record LeaseEntry(String owner, Instant expiresAt) {}
}
