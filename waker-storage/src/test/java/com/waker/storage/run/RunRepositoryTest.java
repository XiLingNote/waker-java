package com.waker.storage.run;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.waker.storage.thread.JdbcThreadMetaRepository;
import com.waker.storage.thread.ThreadMetaRecord;
import java.time.Instant;
import java.util.List;
import java.util.UUID;
import org.flywaydb.core.Flyway;
import org.junit.jupiter.api.Test;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DriverManagerDataSource;

class RunRepositoryTest {

    @Test
    void jdbcRunRepositorySupportsUpsertFilteringPaginationAndThreadLookup() {
        String dbName = "waker_runs_" + UUID.randomUUID().toString().replace("-", "");
        DriverManagerDataSource ds = new DriverManagerDataSource(
                "jdbc:h2:mem:" + dbName + ";MODE=PostgreSQL;DATABASE_TO_LOWER=TRUE;DB_CLOSE_DELAY=-1", "sa", "");
        Flyway.configure()
                .dataSource(ds)
                .locations("classpath:db/migration")
                .load()
                .migrate();
        JdbcTemplate jdbc = new JdbcTemplate(ds);

        JdbcThreadMetaRepository threadMetaRepo = new JdbcThreadMetaRepository(jdbc);
        Instant now = Instant.parse("2026-12-12T04:00:00Z");
        threadMetaRepo.create(new ThreadMetaRecord(
                "thr-1", "u-alice", null, "Alpha", "general-assistant", "idle", 0L, "{}", "{}", null, now, now));
        threadMetaRepo.create(new ThreadMetaRecord(
                "thr-2", "u-alice", null, "Beta", "general-assistant", "idle", 0L, "{}", "{}", null, now, now));
        threadMetaRepo.create(new ThreadMetaRecord(
                "thr-bob", "u-bob", null, "Bob Thread", "general-assistant", "idle", 0L, "{}", "{}", null, now, now));

        verifyContract(new JdbcRunRepository(jdbc), now);
    }

    @Test
    void inMemoryRunRepositoryMatchesJdbcContract() {
        Instant now = Instant.parse("2026-12-12T04:00:00Z");
        verifyContract(new InMemoryRunRepository(), now);
    }

    @Test
    void parsesTokenUsageJsonSafely() {
        RunTokenUsage parsed = RunTokenUsage.parse(
                "{\"input_tokens\":1200,\"output_tokens\":300,\"cached_tokens\":400,\"total_tokens\":1500,\"estimated\":false,\"last_context_tokens\":900,\"llm_calls\":2}");
        assertEquals(1200L, parsed.inputTokens());
        assertEquals(300L, parsed.outputTokens());
        assertEquals(400L, parsed.cachedTokens());
        assertEquals(1500L, parsed.totalTokens());
        assertFalse(parsed.estimated());
        assertEquals(900L, parsed.lastContextTokens());
        assertEquals(2, parsed.llmCalls());

        RunTokenUsage empty = RunTokenUsage.parse("{invalid-json");
        assertEquals(0L, empty.totalTokens());
    }

    private static void verifyContract(RunRepository repo, Instant now) {
        RunTokenUsage u1 = RunTokenUsage.of(1000, 250, 200, 1250, false, 1000, 1);
        RunTokenUsage u2 = RunTokenUsage.of(500, 150, 0, 650, true, 500, 1);
        RunTokenUsage u3 = RunTokenUsage.of(2000, 400, 500, 2400, false, 1800, 2);

        repo.upsert(new RunRecord(
                "run-1",
                "thr-1",
                "u-alice",
                null,
                "running",
                "gemini-3.5-flash-lite",
                "{}",
                "{}",
                null,
                null,
                RunTokenUsage.empty().toJson(),
                now.minusSeconds(3600),
                null,
                now.minusSeconds(3600),
                now.minusSeconds(3600)));

        // Upsert existing run_id transitions to completed with usage
        repo.upsert(new RunRecord(
                "run-1",
                "thr-1",
                "u-alice",
                null,
                "completed",
                "gemini-3.5-flash-lite",
                "{}",
                "{}",
                null,
                null,
                u1.toJson(),
                now.minusSeconds(3600),
                now.minusSeconds(3595),
                now.minusSeconds(3600),
                now.minusSeconds(3595)));

        repo.upsert(new RunRecord(
                "run-2",
                "thr-1",
                "u-alice",
                null,
                "failed",
                "gemini-4-hydrogen",
                "{}",
                "{}",
                "TIMEOUT",
                "LLM gateway timeout",
                u2.toJson(),
                now.minusSeconds(1800),
                now.minusSeconds(1790),
                now.minusSeconds(1800),
                now.minusSeconds(1790)));

        repo.upsert(new RunRecord(
                "run-3",
                "thr-2",
                "u-alice",
                null,
                "interrupted",
                "gemini-3.5-flash-lite",
                "{}",
                "{}",
                null,
                null,
                u3.toJson(),
                now.minusSeconds(300),
                now.minusSeconds(295),
                now.minusSeconds(300),
                now.minusSeconds(295)));

        // Another user's run must stay isolated
        repo.upsert(new RunRecord(
                "run-bob",
                "thr-bob",
                "u-bob",
                null,
                "completed",
                "gemini-4-hydrogen",
                "{}",
                "{}",
                null,
                null,
                u3.toJson(),
                now.minusSeconds(60),
                now.minusSeconds(55),
                now.minusSeconds(60),
                now.minusSeconds(55)));

        RunRecord loaded1 = repo.findById("run-1").orElseThrow();
        assertEquals("completed", loaded1.status());
        assertEquals(1250L, RunTokenUsage.parse(loaded1.tokenUsageJson()).totalTokens());
        assertEquals(5000L, loaded1.durationMillis());

        assertEquals(3L, repo.countByUser("u-alice", null));
        assertEquals(1L, repo.countByUser("u-alice", "completed"));
        assertEquals(1L, repo.countByUser("u-alice", "failed"));
        assertEquals(1L, repo.countByUser("u-alice", "error"));
        assertEquals(1L, repo.countByUser("u-alice", "interrupted"));
        assertEquals(1L, repo.countByUser("u-bob", null));

        List<RunRecord> page1 = repo.listByUserPaged("u-alice", null, 2, 0);
        assertEquals(2, page1.size());
        assertEquals("run-3", page1.get(0).runId());
        assertEquals("run-2", page1.get(1).runId());

        List<RunRecord> page2 = repo.listByUserPaged("u-alice", null, 2, 2);
        assertEquals(1, page2.size());
        assertEquals("run-1", page2.get(0).runId());

        List<RunRecord> sinceRecent = repo.listByUserSince("u-alice", now.minusSeconds(2000));
        assertEquals(2, sinceRecent.size());
        assertEquals("run-3", sinceRecent.get(0).runId());

        List<RunRecord> thr1Runs = repo.listByThreadAndUser("thr-1", "u-alice");
        assertEquals(2, thr1Runs.size());
        assertEquals("run-2", thr1Runs.get(0).runId());
        assertEquals("run-1", thr1Runs.get(1).runId());
        assertTrue(repo.listByThreadAndUser("thr-1", "u-bob").isEmpty());
    }
}
