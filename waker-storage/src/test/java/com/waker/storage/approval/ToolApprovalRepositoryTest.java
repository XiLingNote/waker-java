package com.waker.storage.approval;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.waker.common.error.ErrorCode;
import com.waker.common.error.WakerException;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.Callable;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.atomic.AtomicInteger;
import org.flywaydb.core.Flyway;
import org.junit.jupiter.api.Test;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DriverManagerDataSource;

class ToolApprovalRepositoryTest {

    @Test
    void jdbcRepositorySupportsCrudCasConcurrencyAndExpiryWithFlywayV002() throws Exception {
        String dbName = "waker_apr_" + UUID.randomUUID().toString().replace("-", "");
        DriverManagerDataSource dataSource = new DriverManagerDataSource(
                "jdbc:h2:mem:" + dbName + ";MODE=PostgreSQL;DATABASE_TO_LOWER=TRUE;DB_CLOSE_DELAY=-1", "sa", "");
        Flyway.configure()
                .dataSource(dataSource)
                .locations("classpath:db/migration")
                .load()
                .migrate();
        JdbcToolApprovalRepository repo = new JdbcToolApprovalRepository(new JdbcTemplate(dataSource));
        verifyRepositoryContract(repo, false);
    }

    @Test
    void inMemoryRepositorySupportsCrudCasConcurrencyAndExpiry() throws Exception {
        InMemoryToolApprovalRepository repo = new InMemoryToolApprovalRepository();
        verifyRepositoryContract(repo, true);
    }

    private static void verifyRepositoryContract(ToolApprovalRepository repo, boolean expectWakerConflictOnDup)
            throws Exception {
        Instant now = Instant.parse("2026-12-11T10:00:00Z");

        ToolApprovalRecord pending1 = new ToolApprovalRecord(
                "apr-1",
                "sess-1",
                "run-1",
                "ops-oncall",
                "user-1",
                "tc-1",
                "bash",
                "{\"command\":\"rm -rf /tmp/build\"}",
                "critical",
                "pending",
                null,
                "",
                now.plusSeconds(600),
                null,
                now,
                now);
        ToolApprovalRecord pending2 = new ToolApprovalRecord(
                "apr-2",
                "sess-1",
                "run-1",
                "ops-oncall",
                "user-1",
                "tc-2",
                "write_file",
                "{\"path\":\"a.txt\",\"content\":\"hi\"}",
                "medium",
                "pending",
                null,
                "",
                now.plusSeconds(300),
                null,
                now.plusSeconds(1),
                now.plusSeconds(1));
        ToolApprovalRecord expiredPending = new ToolApprovalRecord(
                "apr-exp",
                "sess-2",
                "run-2",
                "ops-oncall",
                "user-2",
                "tc-3",
                "delete_file",
                "{\"path\":\"old.log\"}",
                "high",
                "pending",
                null,
                "",
                now.minusSeconds(30),
                null,
                now.minusSeconds(120),
                now.minusSeconds(120));

        repo.create(pending1);
        repo.create(pending2);
        repo.create(expiredPending);

        if (expectWakerConflictOnDup) {
            WakerException dupEx = assertThrows(WakerException.class, () -> repo.create(pending1));
            assertEquals(ErrorCode.CONFLICT.code(), dupEx.code());
        }

        assertEquals(2, repo.listBySession("sess-1").size());
        assertEquals(2, repo.listPendingByUser("user-1").size());
        assertEquals(1, repo.listPendingByUser("user-2").size());

        List<ToolApprovalRecord> expiredCandidates = repo.listExpiredPending(now);
        assertEquals(1, expiredCandidates.size());
        assertEquals("apr-exp", expiredCandidates.get(0).id());

        // Concurrent CAS decisions on apr-1: exactly 1 succeeds, others return 0
        AtomicInteger wins = new AtomicInteger();
        try (var executor = Executors.newVirtualThreadPerTaskExecutor()) {
            List<Callable<Integer>> racers = new ArrayList<>();
            for (int i = 0; i < 16; i++) {
                final int idx = i;
                racers.add(() -> {
                    int updated = repo.decide(
                            "apr-1",
                            "pending",
                            idx % 2 == 0 ? "approved" : "rejected",
                            "reviewer-" + idx,
                            "race-" + idx,
                            now.plusSeconds(5));
                    if (updated == 1) {
                        wins.incrementAndGet();
                    }
                    return updated;
                });
            }
            List<Future<Integer>> futures = executor.invokeAll(racers);
            for (Future<Integer> f : futures) {
                f.get();
            }
        }
        assertEquals(1, wins.get(), "Exactly one CAS decision must succeed");

        ToolApprovalRecord decided = repo.findById("apr-1").orElseThrow();
        assertTrue("approved".equals(decided.status()) || "rejected".equals(decided.status()));
        assertNotNull(decided.decidedAt());
        assertEquals(1, repo.listPendingByUser("user-1").size());

        // Rejecting apr-2 succeeds once, subsequent CAS fails
        assertEquals(1, repo.decide("apr-2", "pending", "rejected", "user-1", "Too risky", now.plusSeconds(10)));
        assertEquals(0, repo.decide("apr-2", "pending", "approved", "user-1", "Retry", now.plusSeconds(11)));
        assertEquals("rejected", repo.findById("apr-2").orElseThrow().status());
        assertTrue(repo.listPendingByUser("user-1").isEmpty());

        // Batch expiry marks apr-exp as expired and prevents subsequent CAS decision
        assertEquals(1, repo.markExpired(now));
        assertEquals("expired", repo.findById("apr-exp").orElseThrow().status());
        assertTrue(repo.listExpiredPending(now).isEmpty());
        assertEquals(0, repo.decide("apr-exp", "pending", "approved", "user-2", "Late", now.plusSeconds(20)));

        // Revoking session grants only revokes approved records for the matching session/user and is safe when empty
        ToolApprovalRecord approvedForRevoke = new ToolApprovalRecord(
                "apr-grant-1",
                "sess-revoke",
                "run-r1",
                "ops-oncall",
                "user-1",
                "tc-r1",
                "write_file",
                "{}",
                "medium",
                "approved",
                "user-1",
                "Approved once",
                now.plusSeconds(600),
                now,
                now,
                now);
        repo.create(approvedForRevoke);
        assertEquals(0, repo.revokeApprovedBySession("sess-empty", "user-1", "user-1", "reset", now.plusSeconds(30)));
        assertEquals(
                0, repo.revokeApprovedBySession("sess-revoke", "other-user", "other-user", "reset", now.plusSeconds(30)));
        assertEquals(
                1, repo.revokeApprovedBySession("sess-revoke", "user-1", "user-1", "reset", now.plusSeconds(31)));
        assertEquals("revoked", repo.findById("apr-grant-1").orElseThrow().status());
        assertEquals(
                0, repo.revokeApprovedBySession("sess-revoke", "user-1", "user-1", "reset", now.plusSeconds(32)));
    }
}
