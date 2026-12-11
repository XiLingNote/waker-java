package com.waker.runtime.scheduler;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.waker.common.error.ErrorCode;
import com.waker.common.error.WakerException;
import com.waker.common.limiter.PriorityLlmLimiter;
import com.waker.common.trace.TraceContext;
import com.waker.runtime.llm.LlmMetricsRecorder;
import com.waker.runtime.llm.LlmPriorityContext;
import com.waker.runtime.llm.PriorityGuardedModel;
import com.waker.runtime.llm.WakerLlmModelFactory;
import com.waker.storage.scheduler.InMemoryNotificationOutboxRepository;
import com.waker.storage.scheduler.InMemoryScheduledTaskRepository;
import com.waker.storage.scheduler.InMemoryScheduledTaskRunRepository;
import com.waker.storage.scheduler.NotificationOutboxRecord;
import com.waker.storage.scheduler.ScheduledTaskRecord;
import com.waker.storage.scheduler.ScheduledTaskRunRecord;
import io.agentscope.core.message.Msg;
import io.agentscope.core.message.TextBlock;
import io.agentscope.core.model.ChatResponse;
import io.agentscope.core.model.GenerateOptions;
import io.agentscope.core.model.Model;
import io.agentscope.core.model.ToolSchema;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.jupiter.api.Test;
import reactor.core.publisher.Flux;

class CronAndTaskSchedulerServiceTest {

    @Test
    void supports5And6FieldCronAndTimezonePreview() {
        assertEquals("0 */5 * * * *", CronScheduleHelper.normalizeExpression("*/5 * * * *"));
        assertEquals("0 0 9 * * *", CronScheduleHelper.normalizeExpression("0 0 9 * * *"));

        Instant base = Instant.parse("2026-12-11T00:00:00Z"); // 08:00 Asia/Shanghai
        Instant nextShanghai = CronScheduleHelper.nextTrigger("0 9 * * *", "Asia/Shanghai", base);
        assertEquals(Instant.parse("2026-12-11T01:00:00Z"), nextShanghai);

        List<Instant> preview = CronScheduleHelper.preview("0 0 * * * *", "UTC", base, 3);
        assertEquals(3, preview.size());
        assertEquals(Instant.parse("2026-12-11T01:00:00Z"), preview.get(0));
        assertEquals(Instant.parse("2026-12-11T02:00:00Z"), preview.get(1));
        assertEquals(Instant.parse("2026-12-11T03:00:00Z"), preview.get(2));

        WakerException badTz = assertThrows(WakerException.class, () -> CronScheduleHelper.parseZone("Invalid/Zone"));
        assertEquals(ErrorCode.INVALID_ARGUMENT.code(), badTz.code());

        WakerException badCron = assertThrows(WakerException.class, () -> CronScheduleHelper.parseCron("not-a-cron"));
        assertEquals(ErrorCode.INVALID_ARGUMENT.code(), badCron.code());
    }

    @Test
    void executesCronAndOnceTasksIsolatesFailuresPropagatesTraceAndStopsOnToken() {
        InMemoryScheduledTaskRepository taskRepo = new InMemoryScheduledTaskRepository();
        InMemoryScheduledTaskRunRepository runRepo = new InMemoryScheduledTaskRunRepository();
        InMemoryNotificationOutboxRepository outboxRepo = new InMemoryNotificationOutboxRepository();

        CopyOnWriteArrayList<String> observedTraces = new CopyOnWriteArrayList<>();
        CopyOnWriteArrayList<PriorityLlmLimiter.Priority> observedPriorities = new CopyOnWriteArrayList<>();

        TaskSchedulerService.TaskExecutor executor = (task, effectivePrompt) -> {
            observedTraces.add(TraceContext.current().userId() + ":"
                    + TraceContext.current().traceId());
            observedPriorities.add(LlmPriorityContext.current());
            if ("Failing Task".equals(task.name())) {
                throw new IllegalStateException("simulated failure");
            }
            if ("Stop Condition Task".equals(task.name())) {
                assertTrue(effectivePrompt.contains(TaskSchedulerService.STOP_SIGNAL_TOKEN));
                return new TaskSchedulerService.TaskExecutionOutput("Goal reached [STOP_SCHEDULE]", false);
            }
            return new TaskSchedulerService.TaskExecutionOutput("Healthy report", false);
        };

        try (TaskSchedulerService service = new TaskSchedulerService(taskRepo, runRepo, outboxRepo, executor)) {
            Instant past = Instant.now().minusSeconds(60);

            ScheduledTaskRecord failingTask = service.createTask(
                    "u1",
                    new TaskSchedulerService.CreateTaskCommand(
                            "Failing Task",
                            "th-fail",
                            "cron",
                            "*/5 * * * *",
                            null,
                            "UTC",
                            "run fail",
                            null,
                            Map.of("channels", List.of("web"))));
            ScheduledTaskRecord stopTask = service.createTask(
                    "u1",
                    new TaskSchedulerService.CreateTaskCommand(
                            "Stop Condition Task",
                            "th-stop",
                            "cron",
                            "*/5 * * * *",
                            null,
                            "UTC",
                            "watch deploy",
                            "Deployment complete",
                            Map.of("channels", List.of("dingtalk", "web"))));
            ScheduledTaskRecord onceTask = service.createTask(
                    "u1",
                    new TaskSchedulerService.CreateTaskCommand(
                            "One Shot Task",
                            "th-once",
                            "once",
                            null,
                            past,
                            "UTC",
                            "send reminder",
                            null,
                            Map.of("channels", List.of("web"))));

            // Force cron tasks due immediately
            taskRepo.updateStatus(failingTask.id(), "u1", "active", past);
            taskRepo.updateStatus(stopTask.id(), "u1", "active", past);

            // Pause/resume and cross-user isolation check
            service.pauseTask("u1", onceTask.id());
            assertEquals("paused", service.getTask("u1", onceTask.id()).status());
            assertThrows(WakerException.class, () -> service.getTask("u2", onceTask.id()));
            service.resumeTask("u1", onceTask.id());
            taskRepo.updateStatus(onceTask.id(), "u1", "active", past);

            List<ScheduledTaskRunRecord> runs = service.pollAndExecuteDueTasks(Instant.now());
            assertEquals(3, runs.size());

            // All virtual threads ran in BACKGROUND priority with TraceContext propagated
            assertEquals(3, observedPriorities.size());
            assertTrue(observedPriorities.stream().allMatch(p -> p == PriorityLlmLimiter.Priority.BACKGROUND));
            assertTrue(observedTraces.stream().allMatch(t -> t.startsWith("u1:") && !t.endsWith("null")));

            // Failing task failed cleanly AND still advanced next_run_at so it does not spin-loop
            ScheduledTaskRecord afterFail = service.getTask("u1", failingTask.id());
            assertEquals("active", afterFail.status());
            assertNotNull(afterFail.nextRunAt());
            assertTrue(afterFail.nextRunAt().isAfter(past));
            assertEquals(
                    "failed", service.listRuns("u1", failingTask.id(), 5).get(0).status());

            // Stop-condition task transitioned to stopped with null next_run_at
            ScheduledTaskRecord afterStop = service.getTask("u1", stopTask.id());
            assertEquals("stopped", afterStop.status());
            assertNull(afterStop.nextRunAt());
            assertTrue(service.listRuns("u1", stopTask.id(), 5).get(0).stopTriggered());

            // Once task transitioned to completed with null next_run_at
            ScheduledTaskRecord afterOnce = service.getTask("u1", onceTask.id());
            assertEquals("completed", afterOnce.status());
            assertNull(afterOnce.nextRunAt());

            // Outbox received 1 (failing web) + 2 (stop dingtalk, web) + 1 (once web) = 4 pending items
            List<NotificationOutboxRecord> pending = outboxRepo.listPending(20);
            assertEquals(4, pending.size());

            // Dispatch outbox with failure on dingtalk, success on web
            AtomicInteger delivered = new AtomicInteger();
            TaskSchedulerService.OutboxDispatchResult dispatchResult = service.dispatchPendingOutbox(20, entry -> {
                if ("dingtalk".equals(entry.channelType())) {
                    throw new RuntimeException("webhook unreachable");
                }
                delivered.incrementAndGet();
            });
            assertEquals(4, dispatchResult.processedCount());
            assertEquals(3, dispatchResult.sentCount());
            assertEquals(1, dispatchResult.failedCount());
            assertEquals(3, delivered.get());
            assertTrue(outboxRepo.listPending(20).isEmpty());
        }
    }

    @Test
    void defaultBackgroundLlmExecutorUsesBackgroundPriorityAndDoesNotPreemptForeground() {
        InMemoryScheduledTaskRepository taskRepo = new InMemoryScheduledTaskRepository();
        InMemoryScheduledTaskRunRepository runRepo = new InMemoryScheduledTaskRunRepository();
        InMemoryNotificationOutboxRepository outboxRepo = new InMemoryNotificationOutboxRepository();

        PriorityLlmLimiter limiter = new PriorityLlmLimiter(1);
        AtomicReference<GenerateOptions> capturedOpts = new AtomicReference<>();
        WakerLlmModelFactory modelFactory = name -> {
            Model delegate = new Model() {
                @Override
                public Flux<ChatResponse> stream(List<Msg> messages, List<ToolSchema> tools, GenerateOptions options) {
                    capturedOpts.set(options);
                    return Flux.just(ChatResponse.builder()
                            .content(List.of(TextBlock.builder()
                                    .text("background result")
                                    .build()))
                            .finishReason("stop")
                            .build());
                }

                @Override
                public String getModelName() {
                    return "test-model";
                }
            };
            return new PriorityGuardedModel(delegate, limiter, 60L, true, LlmMetricsRecorder.noop(limiter));
        };

        try (TaskSchedulerService service = new TaskSchedulerService(
                taskRepo, runRepo, outboxRepo, null, modelFactory, "general-assistant", "test-model")) {
            ScheduledTaskRecord task = service.createTask(
                    "u1",
                    new TaskSchedulerService.CreateTaskCommand(
                            "LLM Task", "th-1", "cron", "0 * * * *", null, "UTC", "check", null, Map.of()));

            // When foreground holds the single permit, background scheduled run is deferred cleanly
            try (PriorityLlmLimiter.Permit fgPermit = limiter.acquire(PriorityLlmLimiter.Priority.FOREGROUND, 500L)) {
                ScheduledTaskRunRecord deferredRun = service.triggerManually("u1", task.id());
                assertEquals("failed", deferredRun.status());
                assertTrue(deferredRun.errorMessage().contains("Background LLM task deferred"));
            }

            // Once foreground releases permit, manual trigger succeeds cleanly without reasoning_effort
            ScheduledTaskRunRecord okRun = service.triggerManually("u1", task.id());
            assertEquals("completed", okRun.status());
            assertEquals("background result", okRun.outputSummary());
            assertNotNull(capturedOpts.get());
            assertNull(capturedOpts.get().getReasoningEffort());
            assertFalse(okRun.stopTriggered());
        }
    }
}
