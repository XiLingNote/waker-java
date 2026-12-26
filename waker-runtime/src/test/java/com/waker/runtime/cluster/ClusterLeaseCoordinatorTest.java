package com.waker.runtime.cluster;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneId;
import java.util.List;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.Test;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.data.redis.core.script.RedisScript;

class ClusterLeaseCoordinatorTest {

    @Test
    void localCoordinatorEnforcesLeaderExclusivityRenewalAndFailover() {
        MutableClock clock = new MutableClock(Instant.parse("2026-12-26T00:00:00Z"));
        LocalClusterLeaseCoordinator.LeaseTable sharedTable = new LocalClusterLeaseCoordinator.LeaseTable();

        LocalClusterLeaseCoordinator nodeA = new LocalClusterLeaseCoordinator("node-a", clock, sharedTable);
        LocalClusterLeaseCoordinator nodeB = new LocalClusterLeaseCoordinator("node-b", clock, sharedTable);

        Duration ttl = Duration.ofSeconds(30);
        String key = "scheduler:due-tasks";

        assertThat(nodeA.tryAcquireOrRenewLease(key, ttl)).isTrue();
        assertThat(nodeB.tryAcquireOrRenewLease(key, ttl)).isFalse();

        // Non-owner cannot release node-a's lease
        assertThat(nodeB.releaseLease(key)).isFalse();

        // Advance 20s (< 30s TTL) and renew from node-a
        clock.advance(Duration.ofSeconds(20));
        assertThat(nodeA.tryAcquireOrRenewLease(key, ttl)).isTrue();

        // Advance another 20s (40s total, still within renewed 50s window) -> node-b still blocked
        clock.advance(Duration.ofSeconds(20));
        assertThat(nodeB.tryAcquireOrRenewLease(key, ttl)).isFalse();

        // Advance past renewed TTL -> node-b automatically takes over leadership
        clock.advance(Duration.ofSeconds(15));
        assertThat(nodeB.tryAcquireOrRenewLease(key, ttl)).isTrue();
        assertThat(nodeA.tryAcquireOrRenewLease(key, ttl)).isFalse();

        // Transient lock releases immediately after task execution
        AtomicInteger runs = new AtomicInteger();
        assertThat(nodeA.runWithTransientLock("transient:job", ttl, runs::incrementAndGet))
                .isTrue();
        assertThat(runs.get()).isEqualTo(1);
        assertThat(nodeB.runWithTransientLock("transient:job", ttl, runs::incrementAndGet))
                .isTrue();
        assertThat(runs.get()).isEqualTo(2);
    }

    @Test
    @SuppressWarnings("unchecked")
    void redisCoordinatorExecutesLuaScriptsAndHandlesFailuresGracefully() {
        StringRedisTemplate redisTemplate = mock(StringRedisTemplate.class);
        RedisClusterLeaseCoordinator coordinator =
                new RedisClusterLeaseCoordinator(redisTemplate, "waker:test:lease", "replica-1");

        when(redisTemplate.execute(
                        any(RedisScript.class),
                        eq(List.of("waker:test:lease:proactive:signal-watcher")),
                        eq("replica-1"),
                        eq("15000")))
                .thenReturn(1L);

        assertThat(coordinator.mode()).isEqualTo("redis");
        assertThat(coordinator.nodeId()).isEqualTo("replica-1");
        assertThat(coordinator.tryAcquireOrRenewLease("proactive:signal-watcher", Duration.ofSeconds(15)))
                .isTrue();

        when(redisTemplate.execute(
                        any(RedisScript.class),
                        eq(List.of("waker:test:lease:proactive:signal-watcher")),
                        eq("replica-1")))
                .thenReturn(1L);
        assertThat(coordinator.releaseLease("proactive:signal-watcher")).isTrue();

        // Simulate transient Redis failure -> fails closed without throwing
        when(redisTemplate.execute(any(RedisScript.class), any(List.class), any(), any()))
                .thenThrow(new RuntimeException("Redis connection lost"));
        assertThat(coordinator.tryAcquireOrRenewLease("proactive:signal-watcher", Duration.ofSeconds(15)))
                .isFalse();
    }

    private static final class MutableClock extends Clock {
        private Instant current;

        private MutableClock(Instant initial) {
            this.current = initial;
        }

        void advance(Duration delta) {
            this.current = this.current.plus(delta);
        }

        @Override
        public ZoneId getZone() {
            return ZoneId.of("UTC");
        }

        @Override
        public Clock withZone(ZoneId zone) {
            return this;
        }

        @Override
        public Instant instant() {
            return current;
        }
    }
}
