package com.waker.runtime.cluster;

import java.time.Duration;
import java.util.List;
import java.util.Objects;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.data.redis.core.script.DefaultRedisScript;

/**
 * Redis-backed {@link ClusterLeaseCoordinator} executing atomic Lua scripts for leader election,
 * sticky lease renewal, and owner-verified release without {@code KEYS *} scans.
 */
public final class RedisClusterLeaseCoordinator implements ClusterLeaseCoordinator {

    private static final Logger log = LoggerFactory.getLogger(RedisClusterLeaseCoordinator.class);

    private static final DefaultRedisScript<Long> ACQUIRE_OR_RENEW_SCRIPT = new DefaultRedisScript<>(
            """
            local current = redis.call('GET', KEYS[1])
            if (not current) or (current == ARGV[1]) then
                redis.call('SET', KEYS[1], ARGV[1], 'PX', tonumber(ARGV[2]))
                return 1
            end
            return 0
            """,
            Long.class);

    private static final DefaultRedisScript<Long> RELEASE_IF_OWNER_SCRIPT = new DefaultRedisScript<>(
            """
            if redis.call('GET', KEYS[1]) == ARGV[1] then
                return redis.call('DEL', KEYS[1])
            end
            return 0
            """,
            Long.class);

    private final StringRedisTemplate redisTemplate;
    private final String keyPrefix;
    private final String nodeId;

    public RedisClusterLeaseCoordinator(StringRedisTemplate redisTemplate, String keyPrefix) {
        this(redisTemplate, keyPrefix, LocalClusterLeaseCoordinator.generateDefaultNodeId());
    }

    public RedisClusterLeaseCoordinator(StringRedisTemplate redisTemplate, String keyPrefix, String nodeId) {
        this.redisTemplate = Objects.requireNonNull(redisTemplate, "redisTemplate must not be null");
        this.keyPrefix = (keyPrefix == null || keyPrefix.isBlank()) ? "waker:cluster:lease" : keyPrefix.trim();
        if (nodeId == null || nodeId.isBlank()) {
            throw new IllegalArgumentException("nodeId must not be blank");
        }
        this.nodeId = nodeId.trim();
    }

    @Override
    public String nodeId() {
        return nodeId;
    }

    @Override
    public String mode() {
        return "redis";
    }

    @Override
    public boolean tryAcquireOrRenewLease(String leaseKey, Duration ttl) {
        String validKey = LocalClusterLeaseCoordinator.validateKey(leaseKey);
        long ttlMillis = LocalClusterLeaseCoordinator.validateTtlMillis(ttl);
        String redisKey = namespacedKey(validKey);
        try {
            Long acquired =
                    redisTemplate.execute(ACQUIRE_OR_RENEW_SCRIPT, List.of(redisKey), nodeId, Long.toString(ttlMillis));
            return Long.valueOf(1L).equals(acquired);
        } catch (RuntimeException ex) {
            log.warn("Redis cluster lease acquire failed for key={} nodeId={}", redisKey, nodeId, ex);
            return false;
        }
    }

    @Override
    public boolean releaseLease(String leaseKey) {
        String validKey = LocalClusterLeaseCoordinator.validateKey(leaseKey);
        String redisKey = namespacedKey(validKey);
        try {
            Long released = redisTemplate.execute(RELEASE_IF_OWNER_SCRIPT, List.of(redisKey), nodeId);
            return Long.valueOf(1L).equals(released);
        } catch (RuntimeException ex) {
            log.warn("Redis cluster lease release failed for key={} nodeId={}", redisKey, nodeId, ex);
            return false;
        }
    }

    String namespacedKey(String leaseKey) {
        return keyPrefix + ":" + leaseKey;
    }
}
