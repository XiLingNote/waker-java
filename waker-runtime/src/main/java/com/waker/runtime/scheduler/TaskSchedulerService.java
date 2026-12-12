package com.waker.runtime.scheduler;

import com.fasterxml.jackson.core.type.TypeReference;
import com.waker.common.error.ErrorCode;
import com.waker.common.error.WakerException;
import com.waker.common.json.JsonUtils;
import com.waker.common.limiter.PriorityLlmLimiter;
import com.waker.common.trace.TraceContext;
import com.waker.runtime.agent.DigitalEmployeeAgentFactory;
import com.waker.runtime.llm.LlmPriorityContext;
import com.waker.runtime.llm.WakerLlmModelFactory;
import com.waker.storage.scheduler.NotificationOutboxRecord;
import com.waker.storage.scheduler.NotificationOutboxRepository;
import com.waker.storage.scheduler.ScheduledTaskRecord;
import com.waker.storage.scheduler.ScheduledTaskRepository;
import com.waker.storage.scheduler.ScheduledTaskRunRecord;
import com.waker.storage.scheduler.ScheduledTaskRunRepository;
import io.agentscope.core.agent.RuntimeContext;
import io.agentscope.core.message.ContentBlock;
import io.agentscope.core.message.Msg;
import io.agentscope.core.message.MsgRole;
import io.agentscope.core.message.TextBlock;
import io.agentscope.core.model.ChatResponse;
import io.agentscope.core.model.GenerateOptions;
import io.agentscope.core.model.Model;
import io.agentscope.harness.agent.HarnessAgent;
import java.time.Instant;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.locks.ReentrantLock;
import java.util.function.IntFunction;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.DisposableBean;

/**
 * Persistent task scheduler supporting Cron and one-shot tasks, timezone-aware next-run calculation,
 * pause/resume/manual trigger, {@code [STOP_SCHEDULE]} auto-termination, virtual-thread failure isolation,
 * {@link PriorityLlmLimiter.Priority#BACKGROUND} priority protection, and idempotent outbox enqueueing/dispatching.
 */
public final class TaskSchedulerService implements AutoCloseable, DisposableBean {

    private static final Logger log = LoggerFactory.getLogger(TaskSchedulerService.class);
    public static final String STOP_SIGNAL_TOKEN = "[STOP_SCHEDULE]";

    @FunctionalInterface
    public interface TaskExecutor {
        TaskExecutionOutput execute(ScheduledTaskRecord task, String effectivePrompt);
    }

    @FunctionalInterface
    public interface NotificationDispatcher {
        void dispatch(NotificationOutboxRecord record);
    }

    public record TaskExecutionOutput(String summary, boolean stopTriggered) {}

    public record OutboxDispatchResult(int processedCount, int sentCount, int failedCount) {}

    public record CreateTaskCommand(
            String name,
            String threadId,
            String scheduleType,
            String cronExpression,
            Instant runAt,
            String timezone,
            String prompt,
            String stopCondition,
            Map<String, Object> notificationConfig) {}

    private final ScheduledTaskRepository taskRepository;
    private final ScheduledTaskRunRepository runRepository;
    private final NotificationOutboxRepository outboxRepository;
    private final TaskExecutor taskExecutor;
    private final NotificationDispatcher defaultDispatcher;
    private final IntFunction<OutboxDispatchResult> batchOutboxDispatcher;
    private final ReentrantLock pollLock = new ReentrantLock();
    private final ReentrantLock outboxLock = new ReentrantLock();
    private final ExecutorService virtualExecutor = Executors.newVirtualThreadPerTaskExecutor();

    public TaskSchedulerService(
            ScheduledTaskRepository taskRepository,
            ScheduledTaskRunRepository runRepository,
            NotificationOutboxRepository outboxRepository,
            DigitalEmployeeAgentFactory agentFactory,
            WakerLlmModelFactory modelFactory,
            String defaultEmployeeId,
            String defaultModel) {
        this(
                taskRepository,
                runRepository,
                outboxRepository,
                defaultBackgroundExecutor(agentFactory, modelFactory, defaultEmployeeId, defaultModel),
                null,
                null);
    }

    public TaskSchedulerService(
            ScheduledTaskRepository taskRepository,
            ScheduledTaskRunRepository runRepository,
            NotificationOutboxRepository outboxRepository,
            DigitalEmployeeAgentFactory agentFactory,
            WakerLlmModelFactory modelFactory,
            String defaultEmployeeId,
            String defaultModel,
            IntFunction<OutboxDispatchResult> batchOutboxDispatcher) {
        this(
                taskRepository,
                runRepository,
                outboxRepository,
                defaultBackgroundExecutor(agentFactory, modelFactory, defaultEmployeeId, defaultModel),
                null,
                batchOutboxDispatcher);
    }

    public TaskSchedulerService(
            ScheduledTaskRepository taskRepository,
            ScheduledTaskRunRepository runRepository,
            NotificationOutboxRepository outboxRepository,
            TaskExecutor taskExecutor) {
        this(taskRepository, runRepository, outboxRepository, taskExecutor, null, null);
    }

    public TaskSchedulerService(
            ScheduledTaskRepository taskRepository,
            ScheduledTaskRunRepository runRepository,
            NotificationOutboxRepository outboxRepository,
            TaskExecutor taskExecutor,
            NotificationDispatcher defaultDispatcher) {
        this(taskRepository, runRepository, outboxRepository, taskExecutor, defaultDispatcher, null);
    }

    public TaskSchedulerService(
            ScheduledTaskRepository taskRepository,
            ScheduledTaskRunRepository runRepository,
            NotificationOutboxRepository outboxRepository,
            TaskExecutor taskExecutor,
            NotificationDispatcher defaultDispatcher,
            IntFunction<OutboxDispatchResult> batchOutboxDispatcher) {
        this.taskRepository = Objects.requireNonNull(taskRepository, "taskRepository must not be null");
        this.runRepository = Objects.requireNonNull(runRepository, "runRepository must not be null");
        this.outboxRepository = Objects.requireNonNull(outboxRepository, "outboxRepository must not be null");
        this.taskExecutor = Objects.requireNonNull(taskExecutor, "taskExecutor must not be null");
        this.defaultDispatcher = defaultDispatcher;
        this.batchOutboxDispatcher = batchOutboxDispatcher;
    }

    public ScheduledTaskRecord createTask(String userId, CreateTaskCommand command) {
        if (userId == null || userId.isBlank()) {
            throw new WakerException(ErrorCode.INVALID_ARGUMENT, "userId must not be blank");
        }
        Objects.requireNonNull(command, "command must not be null");
        if (command.name() == null || command.name().isBlank()) {
            throw new WakerException(ErrorCode.INVALID_ARGUMENT, "Task name must not be blank");
        }
        if (command.prompt() == null || command.prompt().isBlank()) {
            throw new WakerException(ErrorCode.INVALID_ARGUMENT, "Task prompt must not be blank");
        }

        String scheduleType =
                (command.scheduleType() == null || command.scheduleType().isBlank())
                        ? "cron"
                        : command.scheduleType().trim().toLowerCase(Locale.ROOT);
        String timezone = (command.timezone() == null || command.timezone().isBlank())
                ? "UTC"
                : command.timezone().trim();
        CronScheduleHelper.parseZone(timezone);

        Instant now = Instant.now();
        String normalizedCron = "";
        Instant runAt = null;
        Instant nextRunAt;

        if ("once".equals(scheduleType)) {
            if (command.runAt() == null) {
                throw new WakerException(ErrorCode.INVALID_ARGUMENT, "run_at is required for one-shot tasks");
            }
            runAt = command.runAt();
            nextRunAt = command.runAt();
        } else if ("cron".equals(scheduleType)) {
            CronScheduleHelper.parseCron(command.cronExpression());
            normalizedCron = CronScheduleHelper.normalizeExpression(command.cronExpression());
            nextRunAt = CronScheduleHelper.nextTrigger(normalizedCron, timezone, now);
        } else {
            throw new WakerException(ErrorCode.INVALID_ARGUMENT, "Unsupported schedule_type: " + scheduleType);
        }

        String notifJson = command.notificationConfig() == null
                        || command.notificationConfig().isEmpty()
                ? "{}"
                : JsonUtils.toJson(command.notificationConfig());

        ScheduledTaskRecord record = new ScheduledTaskRecord(
                UUID.randomUUID().toString(),
                userId,
                command.threadId(),
                command.name().trim(),
                scheduleType,
                normalizedCron,
                runAt,
                timezone,
                command.prompt().trim(),
                normalizeOptional(command.stopCondition()),
                "active",
                null,
                nextRunAt,
                notifJson,
                now,
                now);
        taskRepository.create(record);
        return record;
    }

    public List<ScheduledTaskRecord> listTasks(String userId) {
        return taskRepository.listByUser(userId);
    }

    public ScheduledTaskRecord getTask(String userId, String taskId) {
        return requireOwnedTask(userId, taskId);
    }

    public ScheduledTaskRecord pauseTask(String userId, String taskId) {
        ScheduledTaskRecord task = requireOwnedTask(userId, taskId);
        taskRepository.updateStatus(task.id(), userId, "paused", null);
        return requireOwnedTask(userId, taskId);
    }

    public ScheduledTaskRecord resumeTask(String userId, String taskId) {
        ScheduledTaskRecord task = requireOwnedTask(userId, taskId);
        Instant now = Instant.now();
        Instant nextRunAt = "once".equals(task.scheduleType())
                ? (task.runAt() != null && task.runAt().isAfter(now) ? task.runAt() : now)
                : CronScheduleHelper.nextTrigger(task.cronExpression(), task.timezone(), now);
        taskRepository.updateStatus(task.id(), userId, "active", nextRunAt);
        return requireOwnedTask(userId, taskId);
    }

    public void deleteTask(String userId, String taskId) {
        requireOwnedTask(userId, taskId);
        taskRepository.deleteById(taskId, userId);
    }

    public List<ScheduledTaskRunRecord> listRuns(String userId, String taskId, int limit) {
        requireOwnedTask(userId, taskId);
        return runRepository.listByTask(taskId, limit);
    }

    public ScheduledTaskRunRecord triggerManually(String userId, String taskId) {
        ScheduledTaskRecord task = requireOwnedTask(userId, taskId);
        return executeTaskIsolated(task, "manual", Instant.now());
    }

    /**
     * Polls all due active tasks and executes each in an isolated virtual thread with {@link TraceContext}
     * propagation so one failing task never disrupts sibling tasks.
     */
    public List<ScheduledTaskRunRecord> pollAndExecuteDueTasks(Instant now) {
        Instant refTime = now == null ? Instant.now() : now;
        if (!pollLock.tryLock()) {
            log.debug("Skipping scheduled task poll because previous poll cycle is still running");
            return List.of();
        }
        try {
            List<ScheduledTaskRecord> dueTasks = taskRepository.findDueTasks(refTime, 50);
            if (dueTasks.isEmpty()) {
                return List.of();
            }
            TraceContext baseTrace = TraceContext.current();
            List<Future<ScheduledTaskRunRecord>> futures = new ArrayList<>(dueTasks.size());
            for (ScheduledTaskRecord task : dueTasks) {
                TraceContext taskTrace = baseTrace.withUserId(task.userId()).withThreadId(task.threadId());
                if (taskTrace.traceId() == null || taskTrace.traceId().isBlank()) {
                    taskTrace = taskTrace.withTraceId(TraceContext.generateTraceId());
                }
                String triggerType = "once".equals(task.scheduleType()) ? "once" : "cron";
                futures.add(
                        virtualExecutor.submit(taskTrace.wrap(() -> executeTaskIsolated(task, triggerType, refTime))));
            }

            List<ScheduledTaskRunRecord> results = new ArrayList<>(futures.size());
            for (Future<ScheduledTaskRunRecord> future : futures) {
                try {
                    results.add(future.get());
                } catch (InterruptedException ex) {
                    Thread.currentThread().interrupt();
                    break;
                } catch (Exception ex) {
                    log.error("Unexpected scheduler future error", ex);
                }
            }
            return List.copyOf(results);
        } finally {
            pollLock.unlock();
        }
    }

    /**
     * Dispatches pending notification outbox entries using the configured {@link NotificationDispatcher}.
     */
    public OutboxDispatchResult dispatchPendingOutbox(int limit) {
        if (defaultDispatcher != null) {
            return dispatchPendingOutbox(limit, defaultDispatcher);
        }
        if (batchOutboxDispatcher != null) {
            OutboxDispatchResult result = batchOutboxDispatcher.apply(limit);
            return result == null ? new OutboxDispatchResult(0, 0, 0) : result;
        }
        return new OutboxDispatchResult(0, 0, 0);
    }

    /**
     * Dispatches pending notification outbox entries using the supplied {@link NotificationDispatcher}.
     */
    public OutboxDispatchResult dispatchPendingOutbox(int limit, NotificationDispatcher dispatcher) {
        Objects.requireNonNull(dispatcher, "dispatcher must not be null");
        if (!outboxLock.tryLock()) {
            return new OutboxDispatchResult(0, 0, 0);
        }
        try {
            List<NotificationOutboxRecord> pending = outboxRepository.listPending(limit);
            int sent = 0;
            int failed = 0;
            for (NotificationOutboxRecord entry : pending) {
                try {
                    dispatcher.dispatch(entry);
                    outboxRepository.markSent(entry.id());
                    sent++;
                } catch (Exception ex) {
                    String err = ex.getMessage() == null ? ex.getClass().getSimpleName() : ex.getMessage();
                    outboxRepository.markFailed(entry.id(), err);
                    failed++;
                    log.warn("Outbox delivery failed id={} channel={}: {}", entry.id(), entry.channelType(), err);
                }
            }
            return new OutboxDispatchResult(pending.size(), sent, failed);
        } finally {
            outboxLock.unlock();
        }
    }

    private ScheduledTaskRunRecord executeTaskIsolated(
            ScheduledTaskRecord task, String triggerType, Instant executionTime) {
        String runId = UUID.randomUUID().toString();
        Instant startedAt = executionTime == null ? Instant.now() : executionTime;
        runRepository.create(new ScheduledTaskRunRecord(
                runId,
                task.id(),
                task.userId(),
                task.threadId(),
                triggerType,
                "running",
                "",
                null,
                false,
                startedAt,
                null,
                startedAt,
                startedAt));

        try {
            String effectivePrompt = buildEffectivePrompt(task);
            TaskExecutionOutput output = LlmPriorityContext.withPriority(
                    PriorityLlmLimiter.Priority.BACKGROUND, () -> taskExecutor.execute(task, effectivePrompt));
            String summary = output == null || output.summary() == null
                    ? ""
                    : output.summary().trim();
            boolean stopTriggered = (output != null && output.stopTriggered()) || summary.contains(STOP_SIGNAL_TOKEN);

            runRepository.markCompleted(runId, summary, stopTriggered);
            advanceSchedule(task, startedAt, stopTriggered, triggerType);
            enqueueNotifications(task, runId, stopTriggered ? "stopped" : "completed", summary, null);

            Instant finishedAt = Instant.now();
            return new ScheduledTaskRunRecord(
                    runId,
                    task.id(),
                    task.userId(),
                    task.threadId(),
                    triggerType,
                    stopTriggered ? "stopped" : "completed",
                    summary,
                    null,
                    stopTriggered,
                    startedAt,
                    finishedAt,
                    startedAt,
                    finishedAt);
        } catch (Exception ex) {
            String errorMsg = ex.getMessage() == null ? ex.getClass().getSimpleName() : ex.getMessage();
            log.warn("Scheduled task execution failed taskId={} runId={}: {}", task.id(), runId, errorMsg);
            runRepository.markFailed(runId, errorMsg);
            // Failure isolation: always advance next_run_at so a failing task never spin-loops immediately
            advanceSchedule(task, startedAt, false, triggerType);
            enqueueNotifications(task, runId, "failed", "", errorMsg);

            Instant finishedAt = Instant.now();
            return new ScheduledTaskRunRecord(
                    runId,
                    task.id(),
                    task.userId(),
                    task.threadId(),
                    triggerType,
                    "failed",
                    "",
                    errorMsg,
                    false,
                    startedAt,
                    finishedAt,
                    startedAt,
                    finishedAt);
        }
    }

    private void advanceSchedule(
            ScheduledTaskRecord task, Instant lastRunAt, boolean stopTriggered, String triggerType) {
        if (stopTriggered) {
            taskRepository.updateScheduleAfterRun(task.id(), "stopped", lastRunAt, null);
            return;
        }
        if ("once".equals(task.scheduleType())) {
            taskRepository.updateScheduleAfterRun(task.id(), "completed", lastRunAt, null);
            return;
        }
        if ("manual".equals(triggerType)) {
            taskRepository.updateScheduleAfterRun(task.id(), task.status(), lastRunAt, task.nextRunAt());
            return;
        }
        Instant nextRunAt = CronScheduleHelper.nextTrigger(task.cronExpression(), task.timezone(), lastRunAt);
        String nextStatus = nextRunAt == null ? "completed" : "active";
        taskRepository.updateScheduleAfterRun(task.id(), nextStatus, lastRunAt, nextRunAt);
    }

    private void enqueueNotifications(
            ScheduledTaskRecord task, String runId, String status, String summary, String errorMessage) {
        List<String> channels = extractNotificationChannels(task.notificationConfigJson());
        if (channels.isEmpty()) {
            return;
        }
        Map<String, Object> payload = new LinkedHashMap<>();
        payload.put("task_id", task.id());
        payload.put("task_name", task.name());
        payload.put("run_id", runId);
        payload.put("status", status);
        payload.put("summary", summary);
        if (errorMessage != null) {
            payload.put("error", errorMessage);
        }
        String payloadJson = JsonUtils.toJson(payload);
        Instant now = Instant.now();
        for (String channel : channels) {
            String outboxId = NotificationOutboxRepository.deterministicId("task:" + task.id(), runId, channel);
            outboxRepository.enqueueIfAbsent(new NotificationOutboxRecord(
                    outboxId, task.userId(), task.id(), channel, payloadJson, "pending", 0, null, now, now));
        }
    }

    private static List<String> extractNotificationChannels(String notificationConfigJson) {
        if (notificationConfigJson == null || notificationConfigJson.isBlank() || "{}".equals(notificationConfigJson)) {
            return List.of();
        }
        try {
            Map<String, Object> map = JsonUtils.mapper().readValue(notificationConfigJson, new TypeReference<>() {});
            Object rawChannels = map.get("channels");
            if (rawChannels instanceof List<?> list) {
                Set<String> channels = new LinkedHashSet<>();
                for (Object item : list) {
                    if (item != null && !item.toString().isBlank()) {
                        channels.add(item.toString().trim().toLowerCase(Locale.ROOT));
                    }
                }
                return List.copyOf(channels);
            }
        } catch (Exception ex) {
            log.debug("Failed to parse notification_config_json: {}", ex.getMessage());
        }
        return List.of();
    }

    private static String extractConfiguredEmployeeId(String notificationConfigJson, String defaultEmployeeId) {
        if (notificationConfigJson != null
                && !notificationConfigJson.isBlank()
                && !"{}".equals(notificationConfigJson)) {
            try {
                Map<String, Object> map =
                        JsonUtils.mapper().readValue(notificationConfigJson, new TypeReference<>() {});
                Object employeeId = map.get("employee_id");
                if (employeeId != null && !employeeId.toString().isBlank()) {
                    return employeeId.toString().trim();
                }
            } catch (Exception ignored) {
                // ignore malformed optional config
            }
        }
        return (defaultEmployeeId == null || defaultEmployeeId.isBlank()) ? "general-assistant" : defaultEmployeeId;
    }

    private static String buildEffectivePrompt(ScheduledTaskRecord task) {
        if (task.stopCondition() == null || task.stopCondition().isBlank()) {
            return task.prompt();
        }
        return task.prompt()
                + "\n\n[Auto-Stop Condition]: If the following stop condition is satisfied, include the exact token "
                + STOP_SIGNAL_TOKEN
                + " in your response: "
                + task.stopCondition();
    }

    private ScheduledTaskRecord requireOwnedTask(String userId, String taskId) {
        ScheduledTaskRecord task = taskRepository
                .findById(taskId)
                .orElseThrow(() -> new WakerException(ErrorCode.NOT_FOUND, "Scheduled task not found: " + taskId));
        if (!Objects.equals(userId, task.userId())) {
            throw new WakerException(ErrorCode.NOT_FOUND, "Scheduled task not found: " + taskId);
        }
        return task;
    }

    private static TaskExecutor defaultBackgroundExecutor(
            DigitalEmployeeAgentFactory agentFactory,
            WakerLlmModelFactory modelFactory,
            String defaultEmployeeId,
            String defaultModel) {
        return (task, effectivePrompt) ->
                LlmPriorityContext.withPriority(PriorityLlmLimiter.Priority.BACKGROUND, () -> {
                    String employeeId = extractConfiguredEmployeeId(task.notificationConfigJson(), defaultEmployeeId);
                    if (agentFactory != null) {
                        try {
                            HarnessAgent agent = agentFactory.getOrCreateAgent(employeeId);
                            String sessionId =
                                    (task.threadId() != null && !task.threadId().isBlank())
                                            ? task.threadId()
                                            : "sched:" + task.id();
                            RuntimeContext.Builder ctxBuilder =
                                    RuntimeContext.builder().sessionId(sessionId);
                            if (task.userId() != null && !task.userId().isBlank()) {
                                ctxBuilder.userId(task.userId());
                            }
                            RuntimeContext ctx = ctxBuilder.build();
                            Msg reply = agent.call(effectivePrompt, ctx)
                                    .contextWrite(
                                            LlmPriorityContext.reactorContext(PriorityLlmLimiter.Priority.BACKGROUND))
                                    .block();
                            String content =
                                    reply == null || reply.getTextContent() == null ? "" : reply.getTextContent();
                            return new TaskExecutionOutput(content, content.contains(STOP_SIGNAL_TOKEN));
                        } catch (WakerException ex) {
                            if (!"EMPLOYEE_NOT_FOUND".equals(ex.code()) && !"EMPLOYEE_DISABLED".equals(ex.code())) {
                                throw ex;
                            }
                            log.debug(
                                    "Falling back to direct model execution for taskId={}: {}",
                                    task.id(),
                                    ex.getMessage());
                        }
                    }
                    if (modelFactory != null) {
                        Model model = modelFactory.createModel(defaultModel);
                        List<Msg> messages = List.of(
                                Msg.builder()
                                        .role(MsgRole.SYSTEM)
                                        .textContent(
                                                "You are executing a background scheduled Waker task. Be concise and accurate.")
                                        .build(),
                                Msg.builder()
                                        .role(MsgRole.USER)
                                        .textContent(effectivePrompt)
                                        .build());
                        GenerateOptions options = GenerateOptions.builder()
                                .temperature(0.2)
                                .maxTokens(1024)
                                .build();
                        List<ChatResponse> chunks = model.stream(messages, List.of(), options)
                                .contextWrite(LlmPriorityContext.reactorContext(PriorityLlmLimiter.Priority.BACKGROUND))
                                .collectList()
                                .block();
                        String content = collectResponseText(chunks);
                        return new TaskExecutionOutput(content, content.contains(STOP_SIGNAL_TOKEN));
                    }
                    throw new WakerException(
                            ErrorCode.SERVICE_UNAVAILABLE,
                            "No DigitalEmployeeAgentFactory or WakerLlmModelFactory available");
                });
    }

    private static String collectResponseText(List<ChatResponse> chunks) {
        if (chunks == null || chunks.isEmpty()) {
            return "";
        }
        StringBuilder sb = new StringBuilder();
        for (ChatResponse chunk : chunks) {
            if (chunk == null || chunk.getContent() == null) {
                continue;
            }
            for (ContentBlock block : chunk.getContent()) {
                if (block instanceof TextBlock tb && tb.getText() != null) {
                    sb.append(tb.getText());
                }
            }
        }
        return sb.toString();
    }

    private static String normalizeOptional(String s) {
        return (s == null || s.isBlank()) ? null : s.trim();
    }

    @Override
    public void destroy() {
        close();
    }

    @Override
    public void close() {
        virtualExecutor.shutdownNow();
    }
}
