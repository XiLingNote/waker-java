package com.waker.runtime.cluster;

import java.time.Duration;
import java.util.Objects;

/**
 * Distributed lease and leader-election coordinator for multi-replica (HA) deployments.
 *
 * <p>Single-instance / memory deployments use {@link LocalClusterLeaseCoordinator}; Redis-backed
 * deployments use {@link RedisClusterLeaseCoordinator} with atomic Lua scripts so background
 * schedulers, signal watchers, outbox dispatchers, and stateful IM connectors avoid duplicate
 * execution across replicas and fail over automatically when a leader lease expires.
 */
public interface ClusterLeaseCoordinator {

    /**
     * Unique identifier of the current runtime node/replica holding leases.
     */
    String nodeId();

    /**
     * Coordination mode identifier (e.g. {@code "local"} or {@code "redis"}).
     */
    String mode();

    /**
     * Atomically acquires an unowned lease or renews the lease TTL if already owned by {@link #nodeId()}.
     *
     * @param leaseKey logical lease key (e.g. {@code "scheduler:due-tasks"})
     * @param ttl      positive lease time-to-live
     * @return {@code true} if this node now owns the lease, {@code false} if owned by another active replica
     */
    boolean tryAcquireOrRenewLease(String leaseKey, Duration ttl);

    /**
     * Atomically releases {@code leaseKey} if and only if it is currently owned by {@link #nodeId()}.
     *
     * @return {@code true} if the lease was owned by this node and deleted
     */
    boolean releaseLease(String leaseKey);

    /**
     * Attempts to acquire or renew {@code leaseKey} for {@code ttl} and executes {@code task} if elected.
     * Note: keeps the lease until {@code ttl} expires or renewed on the next poll cycle so periodic leader tasks
     * maintain sticky ownership while healthy; use {@link #runWithTransientLock(String, Duration, Runnable)} when
     * immediate release on completion is desired.
     *
     * @return {@code true} if the lease was acquired/renewed and {@code task} ran
     */
    default boolean runIfLeader(String leaseKey, Duration ttl, Runnable task) {
        Objects.requireNonNull(task, "task must not be null");
        if (!tryAcquireOrRenewLease(leaseKey, ttl)) {
            return false;
        }
        task.run();
        return true;
    }

    /**
     * Acquires {@code leaseKey} for the duration of {@code task} and releases it immediately in a {@code finally}
     * block once {@code task} finishes.
     *
     * @return {@code true} if the lock was acquired and {@code task} ran
     */
    default boolean runWithTransientLock(String leaseKey, Duration ttl, Runnable task) {
        Objects.requireNonNull(task, "task must not be null");
        if (!tryAcquireOrRenewLease(leaseKey, ttl)) {
            return false;
        }
        try {
            task.run();
            return true;
        } finally {
            releaseLease(leaseKey);
        }
    }
}
