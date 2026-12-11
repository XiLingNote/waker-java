package com.waker.runtime.mcp;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import org.junit.jupiter.api.Test;

class McpTaskLeaseManagerTest {

    @Test
    void tracksReferenceCountsAndSupportsIdempotentReleaseAndRenewal() {
        McpOAuthTokenStoreTest.MutableClock clock =
                new McpOAuthTokenStoreTest.MutableClock(Instant.parse("2026-01-01T00:00:00Z"));
        McpTaskLeaseManager manager = new McpTaskLeaseManager(clock, Duration.ofSeconds(60));

        McpTaskLeaseManager.McpLease lease1 = manager.acquireLease("srv::global", "task-1");
        McpTaskLeaseManager.McpLease lease2 = manager.acquireLease("srv::global", "task-2");
        assertEquals(2, manager.activeLeaseCount("srv::global"));
        assertTrue(lease1.isActive());

        // Idempotent double release must only decrement once
        assertTrue(lease1.release());
        assertFalse(lease1.release());
        lease1.close();
        assertEquals(1, manager.activeLeaseCount("srv::global"));
        assertFalse(manager.isIdleEligible("srv::global", Duration.ofSeconds(10)));

        // Renew remaining lease before expiration
        clock.advance(Duration.ofSeconds(50));
        assertTrue(lease2.renew(Duration.ofSeconds(60)));
        clock.advance(Duration.ofSeconds(30));
        assertEquals(1, manager.activeLeaseCount("srv::global"), "Renewed lease should still be active");

        // Release task-2 via releaseTaskLeases
        assertEquals(1, manager.releaseTaskLeases("task-2"));
        assertEquals(0, manager.activeLeaseCount("srv::global"));
    }

    @Test
    void expiresLeasesAndDetectsIdleEvictionEligibility() {
        McpOAuthTokenStoreTest.MutableClock clock =
                new McpOAuthTokenStoreTest.MutableClock(Instant.parse("2026-01-01T00:00:00Z"));
        McpTaskLeaseManager manager = new McpTaskLeaseManager(clock, Duration.ofSeconds(30));

        McpTaskLeaseManager.McpLease lease = manager.acquireLease("srvA::emp1", "sess-1", Duration.ofSeconds(30));
        assertEquals(1, manager.activeLeaseCount("srvA::emp1"));

        // Advance past lease TTL -> expires at t+30s
        clock.advance(Duration.ofSeconds(35));
        assertEquals(1, manager.purgeExpiredLeases());
        assertEquals(0, manager.activeLeaseCount("srvA::emp1"));
        assertFalse(lease.renew(Duration.ofSeconds(30)), "Expired lease cannot be renewed");

        // Idle TTL = 20s from expiration (t+30s -> eligible at t+50s)
        List<String> evicted = new ArrayList<>();
        assertEquals(0, manager.cleanupIdleAndExpired(Duration.ofSeconds(20), null, evicted::add));

        clock.advance(Duration.ofSeconds(20));
        assertEquals(1, manager.cleanupIdleAndExpired(Duration.ofSeconds(20), null, evicted::add));
        assertEquals(List.of("srvA::emp1"), evicted);
    }
}
