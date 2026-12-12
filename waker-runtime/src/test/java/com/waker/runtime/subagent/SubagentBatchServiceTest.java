package com.waker.runtime.subagent;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.fasterxml.jackson.databind.JsonNode;
import com.waker.common.error.ErrorCode;
import com.waker.common.error.WakerException;
import com.waker.common.json.JsonUtils;
import com.waker.storage.subagent.InMemorySubagentBatchRepository;
import com.waker.storage.subagent.SubagentBatchItemRecord;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.Test;

class SubagentBatchServiceTest {

    @Test
    void executesParallelItemsOnVirtualThreadsWithDagDependenciesRetryAndJsonlExport() throws Exception {
        InMemorySubagentBatchRepository repo = new InMemorySubagentBatchRepository();
        AtomicInteger concurrentRunning = new AtomicInteger(0);
        AtomicInteger maxObservedConcurrency = new AtomicInteger(0);
        AtomicBoolean allRanOnVirtualThreads = new AtomicBoolean(true);
        AtomicInteger flakyAttempts = new AtomicInteger(0);
        CountDownLatch parallelGate = new CountDownLatch(2);

        SubagentBatchService.SubagentItemExecutor executor = (batch, item, deps) -> {
            if (!Thread.currentThread().isVirtual()) {
                allRanOnVirtualThreads.set(false);
            }
            if ("a".equals(item.itemKey()) || "b".equals(item.itemKey())) {
                int nowRunning = concurrentRunning.incrementAndGet();
                maxObservedConcurrency.accumulateAndGet(nowRunning, Math::max);
                parallelGate.countDown();
                try {
                    parallelGate.await(2, TimeUnit.SECONDS);
                } catch (InterruptedException ex) {
                    Thread.currentThread().interrupt();
                    throw new RuntimeException("interrupted", ex);
                } finally {
                    concurrentRunning.decrementAndGet();
                }
            }
            if ("b".equals(item.itemKey()) && flakyAttempts.incrementAndGet() == 1) {
                throw new RuntimeException("Simulated transient error on item b");
            }
            if ("merge".equals(item.itemKey())) {
                return new SubagentBatchService.ItemExecutionOutput(
                        "Merged[" + deps.get("a") + " + " + deps.get("b") + "]");
            }
            return new SubagentBatchService.ItemExecutionOutput("Done:" + item.itemKey());
        };

        try (SubagentBatchService service = new SubagentBatchService(repo, executor)) {
            SubagentBatchService.BatchView created = service.createAndStartBatch(
                    "user-1",
                    "thread-batch-1",
                    new SubagentBatchService.CreateBatchCommand(
                            "Parallel Research",
                            3,
                            List.of(
                                    new SubagentBatchService.CreateBatchItemSpec(
                                            "a", "researcher", null, "Study A", List.of()),
                                    new SubagentBatchService.CreateBatchItemSpec(
                                            "b", "researcher", null, "Study B", List.of()),
                                    new SubagentBatchService.CreateBatchItemSpec(
                                            "merge", "synthesizer", null, "Synthesize A and B", List.of("a", "b")))));

            SubagentBatchService.BatchView afterFirstPass = awaitBatchStatus(
                    service, "user-1", "thread-batch-1", created.batch().id(), "partial_failed");
            assertTrue(allRanOnVirtualThreads.get(), "Expected all batch items to execute on virtual threads");
            assertTrue(maxObservedConcurrency.get() >= 2, "Expected parallel execution of independent items");
            assertEquals(1, afterFirstPass.stats().completedItems());
            assertEquals(2, afterFirstPass.stats().failedItems());

            SubagentBatchItemRecord itemB = afterFirstPass.items().stream()
                    .filter(i -> "b".equals(i.itemKey()))
                    .findFirst()
                    .orElseThrow();
            assertEquals("failed", itemB.status());

            // Retry failed item 'b' -> should automatically re-run 'b' AND its downstream dependent 'merge'
            service.retryItem("user-1", "thread-batch-1", created.batch().id(), itemB.id());
            SubagentBatchService.BatchView completed = awaitBatchStatus(
                    service, "user-1", "thread-batch-1", created.batch().id(), "completed");
            assertEquals(3, completed.stats().completedItems());
            assertEquals(0, completed.stats().failedItems());

            SubagentBatchItemRecord merged = completed.items().stream()
                    .filter(i -> "merge".equals(i.itemKey()))
                    .findFirst()
                    .orElseThrow();
            assertEquals("Merged[Done:a + Done:b]", merged.resultSummary());

            // Verify JSONL export has one valid JSON object per item
            String jsonl = service.exportBatchJsonl(
                    "user-1", "thread-batch-1", created.batch().id());
            String[] lines = jsonl.strip().split("\n");
            assertEquals(3, lines.length);
            JsonNode third = JsonUtils.readTree(lines[2]);
            assertEquals("merge", third.get("item_key").asText());
            assertEquals("completed", third.get("status").asText());
            assertEquals("Merged[Done:a + Done:b]", third.get("result_summary").asText());

            // Cross-user isolation
            WakerException notFound = assertThrows(
                    WakerException.class,
                    () -> service.getBatch(
                            "user-2", "thread-batch-1", created.batch().id()));
            assertEquals(ErrorCode.NOT_FOUND, notFound.errorCode());
        }
    }

    @Test
    void supportsPauseResumeAndCancelLifecycle() throws Exception {
        InMemorySubagentBatchRepository repo = new InMemorySubagentBatchRepository();
        CountDownLatch step1Started = new CountDownLatch(1);
        CountDownLatch releaseStep1 = new CountDownLatch(1);

        SubagentBatchService.SubagentItemExecutor executor = (batch, item, deps) -> {
            if ("step-1".equals(item.itemKey())) {
                step1Started.countDown();
                try {
                    releaseStep1.await(5, TimeUnit.SECONDS);
                } catch (InterruptedException ex) {
                    Thread.currentThread().interrupt();
                    throw new RuntimeException("interrupted", ex);
                }
            }
            return new SubagentBatchService.ItemExecutionOutput("OK:" + item.itemKey());
        };

        try (SubagentBatchService service = new SubagentBatchService(repo, executor)) {
            SubagentBatchService.BatchView created = service.createAndStartBatch(
                    "user-1",
                    "thread-pause-1",
                    new SubagentBatchService.CreateBatchCommand(
                            "Sequential Pause Test",
                            1,
                            List.of(
                                    new SubagentBatchService.CreateBatchItemSpec(
                                            "step-1", "researcher", null, "First", List.of()),
                                    new SubagentBatchService.CreateBatchItemSpec(
                                            "step-2", "researcher", null, "Second", List.of("step-1")))));

            assertTrue(step1Started.await(3, TimeUnit.SECONDS));
            SubagentBatchService.BatchView paused = service.pauseBatch(
                    "user-1", "thread-pause-1", created.batch().id());
            assertEquals("paused", paused.batch().status());

            // Release step-1; step-2 must remain pending while paused
            releaseStep1.countDown();
            Thread.sleep(150);
            SubagentBatchService.BatchView whilePaused =
                    service.getBatch("user-1", "thread-pause-1", created.batch().id());
            assertEquals("paused", whilePaused.batch().status());
            assertEquals(1, whilePaused.stats().completedItems());
            assertEquals(1, whilePaused.stats().pendingItems());

            // Resume -> step-2 finishes and batch completes
            service.resumeBatch("user-1", "thread-pause-1", created.batch().id());
            SubagentBatchService.BatchView finished = awaitBatchStatus(
                    service, "user-1", "thread-pause-1", created.batch().id(), "completed");
            assertEquals(2, finished.stats().completedItems());

            // Cancel a running batch
            CountDownLatch blockForever = new CountDownLatch(1);
            CountDownLatch startedCancelTarget = new CountDownLatch(1);
            try (SubagentBatchService cancelService = new SubagentBatchService(repo, (batch, item, deps) -> {
                startedCancelTarget.countDown();
                try {
                    blockForever.await(10, TimeUnit.SECONDS);
                } catch (InterruptedException ex) {
                    Thread.currentThread().interrupt();
                    throw new RuntimeException("cancelled", ex);
                }
                return new SubagentBatchService.ItemExecutionOutput("never");
            })) {
                SubagentBatchService.BatchView running = cancelService.createAndStartBatch(
                        "user-1",
                        "thread-cancel-1",
                        new SubagentBatchService.CreateBatchCommand(
                                "Cancel Test",
                                1,
                                List.of(
                                        new SubagentBatchService.CreateBatchItemSpec(
                                                "c1", "r", null, "Slow", List.of()),
                                        new SubagentBatchService.CreateBatchItemSpec(
                                                "c2", "r", null, "Queued", List.of("c1")))));
                assertTrue(startedCancelTarget.await(3, TimeUnit.SECONDS));
                SubagentBatchService.BatchView cancelled = cancelService.cancelBatch(
                        "user-1", "thread-cancel-1", running.batch().id());
                assertEquals("cancelled", cancelled.batch().status());
                assertEquals(2, cancelled.stats().cancelledItems());
                assertNotNull(cancelled.batch().updatedAt());
            }
        }
    }

    @Test
    void rejectsCyclicDependencies() {
        InMemorySubagentBatchRepository repo = new InMemorySubagentBatchRepository();
        try (SubagentBatchService service =
                new SubagentBatchService(repo, (b, i, d) -> new SubagentBatchService.ItemExecutionOutput("ok"))) {
            WakerException ex = assertThrows(
                    WakerException.class,
                    () -> service.createAndStartBatch(
                            "user-1",
                            "thread-cycle",
                            new SubagentBatchService.CreateBatchCommand(
                                    "Cycle",
                                    2,
                                    List.of(
                                            new SubagentBatchService.CreateBatchItemSpec(
                                                    "x", "r", null, "X", List.of("y")),
                                            new SubagentBatchService.CreateBatchItemSpec(
                                                    "y", "r", null, "Y", List.of("x"))))));
            assertEquals(ErrorCode.INVALID_ARGUMENT, ex.errorCode());
        }
    }

    private static SubagentBatchService.BatchView awaitBatchStatus(
            SubagentBatchService service, String userId, String threadId, String batchId, String expectedStatus)
            throws InterruptedException {
        Instant deadline = Instant.now().plus(Duration.ofSeconds(5));
        SubagentBatchService.BatchView latest = null;
        while (Instant.now().isBefore(deadline)) {
            latest = service.getBatch(userId, threadId, batchId);
            if (expectedStatus.equals(latest.batch().status())) {
                return latest;
            }
            Thread.sleep(25);
        }
        assertEquals(
                expectedStatus,
                latest == null ? null : latest.batch().status(),
                "Batch did not reach expected status in time: "
                        + (latest == null ? "null" : latest.batch().summaryText()));
        return latest;
    }
}
