package com.waker.storage.subagent;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.waker.common.error.ErrorCode;
import com.waker.common.error.WakerException;
import java.time.Instant;
import java.util.List;
import java.util.UUID;
import org.flywaydb.core.Flyway;
import org.junit.jupiter.api.Test;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DriverManagerDataSource;

class SubagentBatchRepositoryDualModeTest {

    @Test
    void jdbcAndInMemoryImplementationsShareIdenticalLifecycleSemantics() {
        verifyRepository(createJdbcRepository());
        verifyRepository(new InMemorySubagentBatchRepository());
    }

    private JdbcSubagentBatchRepository createJdbcRepository() {
        String dbName = "waker_subbatch_" + UUID.randomUUID().toString().replace("-", "");
        DriverManagerDataSource dataSource = new DriverManagerDataSource(
                "jdbc:h2:mem:" + dbName + ";MODE=PostgreSQL;DATABASE_TO_LOWER=TRUE;DB_CLOSE_DELAY=-1", "sa", "");
        Flyway.configure()
                .dataSource(dataSource)
                .locations("classpath:db/migration")
                .load()
                .migrate();
        return new JdbcSubagentBatchRepository(new JdbcTemplate(dataSource));
    }

    private void verifyRepository(SubagentBatchRepository repo) {
        Instant t1 = Instant.parse("2026-12-12T04:00:00Z");
        Instant t2 = Instant.parse("2026-12-12T04:05:00Z");

        SubagentBatchRecord batch1 = new SubagentBatchRecord(
                "batch-1",
                "user-a",
                "thread-1",
                "run-1",
                "running",
                "0/2 completed",
                "{}",
                "{\"title\":\"B1\"}",
                t1,
                t1);
        SubagentBatchRecord batch2 = new SubagentBatchRecord(
                "batch-2",
                "user-a",
                "thread-1",
                "run-2",
                "pending",
                "0/1 completed",
                "{}",
                "{\"title\":\"B2\"}",
                t2,
                t2);
        SubagentBatchRecord otherUserBatch =
                new SubagentBatchRecord("batch-3", "user-b", "thread-1", "run-3", "running", "", "{}", "{}", t2, t2);

        repo.createBatch(batch1);
        repo.createBatch(batch2);
        repo.createBatch(otherUserBatch);

        WakerException dupBatch = assertThrows(WakerException.class, () -> repo.createBatch(batch1));
        assertEquals(ErrorCode.CONFLICT, dupBatch.errorCode());

        assertTrue(repo.findBatchByIdAndUser("batch-1", "user-a").isPresent());
        assertTrue(repo.findBatchByIdAndUser("batch-1", "user-b").isEmpty());

        List<SubagentBatchRecord> listed = repo.listBatchesByThread("thread-1", "user-a", 10, 0);
        assertEquals(2, listed.size());
        assertEquals("batch-2", listed.get(0).id());
        assertEquals("batch-1", listed.get(1).id());

        SubagentBatchItemRecord item1 = new SubagentBatchItemRecord(
                "item-1",
                "batch-1",
                "market",
                "research-analyst",
                null,
                "Analyze market trends",
                "[]",
                "pending",
                null,
                null,
                "",
                "[]",
                "{}",
                null,
                null,
                null,
                t1,
                t1);
        SubagentBatchItemRecord item2 = new SubagentBatchItemRecord(
                "item-2",
                "batch-1",
                "summary",
                "general-assistant",
                "gpt-test",
                "Summarize market trends",
                "[\"market\"]",
                "pending",
                null,
                null,
                "",
                "[]",
                "{}",
                null,
                null,
                null,
                t1.plusSeconds(1),
                t1.plusSeconds(1));
        repo.createItem(item1);
        repo.createItem(item2);

        SubagentBatchItemRecord dupKeyItem = new SubagentBatchItemRecord(
                "item-dup",
                "batch-1",
                "market",
                "general-assistant",
                null,
                "Duplicate key",
                "[]",
                "pending",
                null,
                null,
                "",
                "[]",
                "{}",
                null,
                null,
                null,
                t1.plusSeconds(2),
                t1.plusSeconds(2));
        WakerException dupItem = assertThrows(WakerException.class, () -> repo.createItem(dupKeyItem));
        assertEquals(ErrorCode.CONFLICT, dupItem.errorCode());

        assertEquals(2, repo.listItems("batch-1").size());
        assertEquals(1, repo.acquireLease("item-1", "vt-1", Instant.now().plusSeconds(120)));
        assertEquals(0, repo.acquireLease("item-1", "vt-2", Instant.now().plusSeconds(120)));

        assertEquals(1, repo.markItemFailed("item-1", "Temporary upstream failure"));
        SubagentBatchItemRecord failed = repo.findItem("item-1").orElseThrow();
        assertEquals("failed", failed.status());
        assertEquals("Temporary upstream failure", failed.errorMessage());

        assertEquals(1, repo.resetItemForRetry("item-1"));
        SubagentBatchItemRecord retried = repo.findItem("item-1").orElseThrow();
        assertEquals("pending", retried.status());
        assertNull(retried.errorMessage());
        assertNull(retried.finishedAt());

        assertEquals(1, repo.acquireLease("item-1", "vt-3", Instant.now().plusSeconds(120)));
        assertEquals(1, repo.markItemCompleted("item-1", "Market report ready", "[]", "{}"));
        assertEquals("completed", repo.findItem("item-1").orElseThrow().status());
        assertEquals(0, repo.resetItemForRetry("item-1"));

        assertEquals(1, repo.markItemCancelled("item-2", "Cancelled by test"));
        assertEquals("cancelled", repo.findItem("item-2").orElseThrow().status());

        assertEquals(
                1,
                repo.updateBatchStatus(
                        "batch-1", "cancelled", "Cancelled (1/2 completed)", "{}", "{\"title\":\"B1\"}"));
        assertEquals("cancelled", repo.findBatch("batch-1").orElseThrow().status());
    }
}
