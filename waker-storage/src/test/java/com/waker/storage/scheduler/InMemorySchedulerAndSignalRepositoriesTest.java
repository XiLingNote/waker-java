package com.waker.storage.scheduler;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.waker.storage.signal.InMemoryProactiveDigestRepository;
import com.waker.storage.signal.InMemorySignalEventRepository;
import com.waker.storage.signal.InMemorySignalSourceRepository;
import com.waker.storage.signal.ProactiveDigestRecord;
import com.waker.storage.signal.SignalEventRecord;
import com.waker.storage.signal.SignalSourceRecord;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.Callable;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.Test;

class InMemorySchedulerAndSignalRepositoriesTest {

    @Test
    void inMemorySchedulerRepositoriesSupportCrudDueTasksAndIdempotentOutbox() {
        InMemoryScheduledTaskRepository taskRepo = new InMemoryScheduledTaskRepository();
        InMemoryScheduledTaskRunRepository runRepo = new InMemoryScheduledTaskRunRepository();
        InMemoryNotificationOutboxRepository outboxRepo = new InMemoryNotificationOutboxRepository();

        Instant now = Instant.parse("2026-12-11T10:00:00Z");
        taskRepo.create(new ScheduledTaskRecord(
                "t1",
                "u1",
                "th1",
                "Task 1",
                "cron",
                "0 */5 * * * *",
                null,
                "UTC",
                "Check status",
                null,
                "active",
                null,
                now.minusSeconds(5),
                "{}",
                now,
                now));
        taskRepo.create(new ScheduledTaskRecord(
                "t2",
                "u1",
                null,
                "Task 2",
                "cron",
                "0 */5 * * * *",
                null,
                "UTC",
                "Later",
                null,
                "paused",
                null,
                now.minusSeconds(5),
                "{}",
                now,
                now));

        List<ScheduledTaskRecord> due = taskRepo.findDueTasks(now, 10);
        assertEquals(1, due.size());
        assertEquals("t1", due.get(0).id());

        runRepo.create(new ScheduledTaskRunRecord(
                "r1", "t1", "u1", "th1", "cron", "running", "", null, false, now, null, now, now));
        assertEquals(1, runRepo.markCompleted("r1", "ok", false));
        assertEquals("completed", runRepo.findById("r1").orElseThrow().status());

        String outId = NotificationOutboxRepository.deterministicId("task", "r1", "web");
        NotificationOutboxRecord rec =
                new NotificationOutboxRecord(outId, "u1", "t1", "web", "{\"ok\":true}", "pending", 0, null, now, now);
        assertTrue(outboxRepo.enqueueIfAbsent(rec));
        assertFalse(outboxRepo.enqueueIfAbsent(new NotificationOutboxRecord(
                "random-id", "u1", "t1", "web", "{\"ok\":true}", "pending", 0, null, now, now)));
        assertEquals(1, outboxRepo.markSent(outId));
        assertTrue(outboxRepo.listPending(10).isEmpty());

        assertEquals(
                1,
                taskRepo.updateTask(new ScheduledTaskRecord(
                        "t1",
                        "u1",
                        "th1",
                        "Task 1 Updated",
                        "interval",
                        "",
                        null,
                        "UTC",
                        "Updated prompt",
                        null,
                        "active",
                        null,
                        now.plusSeconds(120),
                        "{\"interval_seconds\":120,\"max_runs\":3,\"run_count\":0}",
                        now,
                        now)));
        assertEquals("Task 1 Updated", taskRepo.findById("t1").orElseThrow().name());
        assertEquals(
                1,
                taskRepo.updateScheduleAndConfigAfterRun(
                        "t1",
                        "completed",
                        now.plusSeconds(120),
                        null,
                        "{\"interval_seconds\":120,\"max_runs\":3,\"run_count\":3}"));
        assertEquals("completed", taskRepo.findById("t1").orElseThrow().status());
        assertTrue(
                taskRepo.findById("t1").orElseThrow().notificationConfigJson().contains("\"run_count\":3"));
    }

    @Test
    void inMemorySignalRepositoriesEnforceAtomicDeduplicationUnderVirtualThreadConcurrency() throws Exception {
        InMemorySignalSourceRepository sourceRepo = new InMemorySignalSourceRepository();
        InMemorySignalEventRepository eventRepo = new InMemorySignalEventRepository();
        InMemoryProactiveDigestRepository digestRepo = new InMemoryProactiveDigestRepository();

        Instant now = Instant.parse("2026-12-11T10:00:00Z");
        SignalSourceRecord source = new SignalSourceRecord(
                "src-1",
                "u1",
                "proj-1",
                "ops-oncall",
                "RSS Feed",
                "rss",
                "https://example.com/rss.xml",
                "{}",
                "0 */10 * * * *",
                true,
                null,
                null,
                now,
                now);
        sourceRepo.create(source);
        assertEquals(1, sourceRepo.listByProject("proj-1", "u1").size());
        assertEquals(1, sourceRepo.updatePollState("src-1", now, "fp-1"));
        assertEquals("fp-1", sourceRepo.findById("src-1").orElseThrow().lastFingerprint());

        AtomicInteger insertedCount = new AtomicInteger();
        try (var executor = Executors.newVirtualThreadPerTaskExecutor()) {
            List<Callable<Boolean>> tasks = new ArrayList<>();
            for (int i = 0; i < 32; i++) {
                final int idx = i;
                tasks.add(() -> {
                    boolean inserted = eventRepo.insertIfAbsent(new SignalEventRecord(
                            "ev-" + idx,
                            "src-1",
                            "same-sha256-hash",
                            "Alert",
                            "https://example.com/1",
                            "{}",
                            null,
                            "pending",
                            "",
                            null,
                            "ops-oncall",
                            null,
                            now));
                    if (inserted) {
                        insertedCount.incrementAndGet();
                    }
                    return inserted;
                });
            }
            List<Future<Boolean>> futures = executor.invokeAll(tasks);
            for (Future<Boolean> future : futures) {
                future.get();
            }
        }
        assertEquals(1, insertedCount.get());
        assertTrue(eventRepo.existsBySourceAndHash("src-1", "same-sha256-hash"));
        SignalEventRecord persisted =
                eventRepo.findBySourceAndHash("src-1", "same-sha256-hash").orElseThrow();
        assertEquals(
                1,
                eventRepo.updateGateResult(
                        persisted.id(),
                        0.88,
                        "trigger",
                        "Important release",
                        "proactive:proj-1:ev",
                        "ops-oncall",
                        now));
        assertEquals(1, eventRepo.listByGateDecision("trigger", 10).size());

        digestRepo.create(new ProactiveDigestRecord(
                "dig-1",
                "u1",
                "proj-1",
                "ops-oncall",
                persisted.id(),
                "proactive:proj-1:ev",
                "Important Release",
                "## Summary\nDetails",
                "high",
                "web",
                "pending",
                null,
                now,
                now));
        assertEquals(1, digestRepo.listByUser("u1", 10, 0).size());
        assertEquals(1, digestRepo.updateDeliveryStatus("dig-1", "acknowledged", now.plusSeconds(5)));
        assertEquals(
                "acknowledged",
                digestRepo.findBySessionId("proactive:proj-1:ev").orElseThrow().deliveryStatus());

        assertEquals(1, eventRepo.deleteById(persisted.id()));
        assertFalse(eventRepo.existsBySourceAndHash("src-1", "same-sha256-hash"));
        assertEquals(1, digestRepo.deleteByIdAndUser("dig-1", "u1"));
        assertEquals(1, sourceRepo.deleteByIdAndUser("src-1", "u1"));
    }
}
