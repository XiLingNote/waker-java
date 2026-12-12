package com.waker.storage.scheduler;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.waker.common.error.ErrorCode;
import com.waker.common.error.WakerException;
import java.time.Instant;
import java.util.List;
import java.util.UUID;
import org.flywaydb.core.Flyway;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DriverManagerDataSource;

class JdbcSchedulerRepositoriesTest {

    private JdbcScheduledTaskRepository taskRepository;
    private JdbcScheduledTaskRunRepository runRepository;
    private JdbcNotificationOutboxRepository outboxRepository;

    @BeforeEach
    void setUp() {
        String dbName = "waker_sched_" + UUID.randomUUID().toString().replace("-", "");
        DriverManagerDataSource dataSource = new DriverManagerDataSource(
                "jdbc:h2:mem:" + dbName + ";MODE=PostgreSQL;DATABASE_TO_LOWER=TRUE;DB_CLOSE_DELAY=-1", "sa", "");
        Flyway.configure()
                .dataSource(dataSource)
                .locations("classpath:db/migration")
                .load()
                .migrate();
        JdbcTemplate jdbcTemplate = new JdbcTemplate(dataSource);
        taskRepository = new JdbcScheduledTaskRepository(jdbcTemplate);
        runRepository = new JdbcScheduledTaskRunRepository(jdbcTemplate);
        outboxRepository = new JdbcNotificationOutboxRepository(jdbcTemplate);
    }

    @Test
    void supportsScheduledTaskLifecycleDueQueryAndRunHistory() {
        Instant now = Instant.parse("2026-12-11T10:00:00Z");
        ScheduledTaskRecord dueTask = new ScheduledTaskRecord(
                "task-1",
                "user-1",
                "thread-1",
                "Morning Briefing",
                "cron",
                "0 0 9 * * *",
                null,
                "Asia/Shanghai",
                "Summarize daily alerts",
                "No alerts for 3 days",
                "active",
                null,
                now.minusSeconds(60),
                "{\"channels\":[\"web\",\"dingtalk\"]}",
                now,
                now);
        ScheduledTaskRecord futureTask = new ScheduledTaskRecord(
                "task-2",
                "user-1",
                null,
                "Future Check",
                "once",
                "",
                now.plusSeconds(600),
                "UTC",
                "Run once later",
                null,
                "active",
                null,
                now.plusSeconds(600),
                "{}",
                now,
                now);
        taskRepository.create(dueTask);
        taskRepository.create(futureTask);

        WakerException conflict = assertThrows(WakerException.class, () -> taskRepository.create(dueTask));
        assertEquals(ErrorCode.CONFLICT.code(), conflict.code());

        assertEquals(2, taskRepository.listByUser("user-1").size());
        assertTrue(taskRepository.findByIdAndUser("task-1", "wrong-user").isEmpty());
        assertTrue(taskRepository.findByIdAndUser("task-1", "user-1").isPresent());

        List<ScheduledTaskRecord> dueList = taskRepository.findDueTasks(now, 10);
        assertEquals(1, dueList.size());
        assertEquals("task-1", dueList.get(0).id());

        ScheduledTaskRunRecord run1 = new ScheduledTaskRunRecord(
                "run-1", "task-1", "user-1", "thread-1", "cron", "running", "", null, false, now, null, now, now);
        runRepository.create(run1);
        assertEquals(1, runRepository.markCompleted("run-1", "All clear [STOP_SCHEDULE]", true));

        ScheduledTaskRunRecord loadedRun = runRepository.findById("run-1").orElseThrow();
        assertEquals("stopped", loadedRun.status());
        assertTrue(loadedRun.stopTriggered());
        assertNotNull(loadedRun.finishedAt());

        ScheduledTaskRunRecord run2 = new ScheduledTaskRunRecord(
                "run-2",
                "task-1",
                "user-1",
                "thread-1",
                "manual",
                "running",
                "",
                null,
                false,
                now.plusSeconds(10),
                null,
                now.plusSeconds(10),
                now.plusSeconds(10));
        runRepository.create(run2);
        assertEquals(1, runRepository.markFailed("run-2", "Upstream timeout"));
        assertEquals("failed", runRepository.findById("run-2").orElseThrow().status());
        assertEquals(2, runRepository.listByTask("task-1", 10).size());

        assertEquals(1, taskRepository.updateScheduleAfterRun("task-1", "stopped", now, null));
        assertTrue(taskRepository.findDueTasks(now, 10).isEmpty());

        assertEquals(1, taskRepository.updateStatus("task-2", "user-1", "paused", null));
        assertEquals("paused", taskRepository.findById("task-2").orElseThrow().status());

        ScheduledTaskRecord edited = new ScheduledTaskRecord(
                "task-2",
                "user-1",
                "thread-2",
                "Future Check v2",
                "interval",
                "",
                null,
                "Asia/Shanghai",
                "Run every 5m",
                "Stop when done",
                "active",
                null,
                now.plusSeconds(300),
                "{\"interval_seconds\":300,\"max_runs\":5,\"run_count\":0}",
                now,
                now);
        assertEquals(1, taskRepository.updateTask(edited));
        ScheduledTaskRecord reloaded = taskRepository.findById("task-2").orElseThrow();
        assertEquals("Future Check v2", reloaded.name());
        assertEquals("interval", reloaded.scheduleType());
        assertTrue(reloaded.notificationConfigJson().contains("\"interval_seconds\":300"));
        assertEquals(
                1,
                taskRepository.updateScheduleAndConfigAfterRun(
                        "task-2",
                        "active",
                        now.plusSeconds(300),
                        now.plusSeconds(600),
                        "{\"interval_seconds\":300,\"max_runs\":5,\"run_count\":1}"));
        assertTrue(taskRepository
                .findById("task-2")
                .orElseThrow()
                .notificationConfigJson()
                .contains("\"run_count\":1"));

        assertEquals(0, taskRepository.deleteById("task-2", "wrong-user"));
        assertEquals(1, taskRepository.deleteById("task-2", "user-1"));
        assertTrue(taskRepository.findById("task-2").isEmpty());
    }

    @Test
    void supportsOutboxEnqueueIfAbsentDeduplicationAndRetryTracking() {
        Instant now = Instant.parse("2026-12-11T10:00:00Z");
        taskRepository.create(new ScheduledTaskRecord(
                "task-outbox",
                "user-1",
                null,
                "Outbox Task",
                "cron",
                "0 * * * * *",
                null,
                "UTC",
                "ping",
                null,
                "active",
                null,
                now.plusSeconds(60),
                "{}",
                now,
                now));

        String detId = NotificationOutboxRepository.deterministicId("task", "run-100", "dingtalk");
        assertTrue(detId.length() <= 64);
        assertEquals(detId, NotificationOutboxRepository.deterministicId("task", "run-100", "dingtalk"));

        String payload = "{\"task_id\":\"task-outbox\",\"run_id\":\"run-100\",\"status\":\"completed\"}";
        NotificationOutboxRecord first = new NotificationOutboxRecord(
                detId, "user-1", "task-outbox", "dingtalk", payload, "pending", 0, null, now, now);
        assertTrue(outboxRepository.enqueueIfAbsent(first));

        // 1. Duplicate primary key must be rejected atomically
        assertFalse(outboxRepository.enqueueIfAbsent(first));

        // 2. Different random ID but identical (taskId, channelType, payloadJson) must also be deduplicated
        NotificationOutboxRecord dupTuple = new NotificationOutboxRecord(
                "other-id-999", "user-1", "task-outbox", "dingtalk", payload, "pending", 0, null, now, now);
        assertFalse(outboxRepository.enqueueIfAbsent(dupTuple));
        assertTrue(outboxRepository.existsByTaskAndChannelAndPayload("task-outbox", "dingtalk", payload));

        // 3. Different channel succeeds
        String webId = NotificationOutboxRepository.deterministicId("task", "run-100", "web");
        NotificationOutboxRecord webOutbox = new NotificationOutboxRecord(
                webId, "user-1", "task-outbox", "web", payload, "pending", 0, null, now, now);
        assertTrue(outboxRepository.enqueueIfAbsent(webOutbox));

        // 4. Digest outbox with null taskId deduplicated by deterministic primary key
        String digestOutId = NotificationOutboxRepository.deterministicId("digest", "dig-1", "web");
        NotificationOutboxRecord digestOut = new NotificationOutboxRecord(
                digestOutId, "user-1", null, "web", "{\"digest_id\":\"dig-1\"}", "pending", 0, null, now, now);
        assertTrue(outboxRepository.enqueueIfAbsent(digestOut));
        assertFalse(outboxRepository.enqueueIfAbsent(digestOut));

        assertEquals(3, outboxRepository.listPending(20).size());
        assertEquals(2, outboxRepository.listByTask("task-outbox").size());
        assertEquals(3, outboxRepository.listByUser("user-1", 20).size());

        assertEquals(1, outboxRepository.markFailed(detId, "Webhook 502"));
        NotificationOutboxRecord failed = outboxRepository.findById(detId).orElseThrow();
        assertEquals("failed", failed.status());
        assertEquals(1, failed.retryCount());
        assertEquals("Webhook 502", failed.lastError());

        assertEquals(1, outboxRepository.markSent(webId));
        assertEquals("sent", outboxRepository.findById(webId).orElseThrow().status());
        assertEquals(1, outboxRepository.listPending(20).size());
    }
}
