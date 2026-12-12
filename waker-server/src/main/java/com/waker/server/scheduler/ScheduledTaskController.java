package com.waker.server.scheduler;

import com.fasterxml.jackson.annotation.JsonAlias;
import com.fasterxml.jackson.annotation.JsonProperty;
import com.waker.common.error.ErrorCode;
import com.waker.common.error.WakerException;
import com.waker.runtime.scheduler.CronScheduleHelper;
import com.waker.runtime.scheduler.TaskSchedulerService;
import com.waker.server.auth.AuthContext;
import com.waker.server.auth.AuthenticatedUser;
import com.waker.storage.scheduler.ScheduledTaskRecord;
import com.waker.storage.scheduler.ScheduledTaskRunRecord;
import java.time.Instant;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PatchMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

/**
 * REST endpoints for scheduled tasks: cron preview, CRUD, inline editing, interval schedules,
 * safety limits ({@code max_runs}/{@code end_at}), pause/resume/manual trigger, and run history.
 */
@RestController
@RequestMapping("/api/scheduled-tasks")
public final class ScheduledTaskController {

    private final TaskSchedulerService schedulerService;

    public ScheduledTaskController(TaskSchedulerService schedulerService) {
        this.schedulerService = Objects.requireNonNull(schedulerService, "schedulerService must not be null");
    }

    @PostMapping("/preview-cron")
    public Map<String, Object> previewCron(@RequestBody PreviewCronRequest request) {
        AuthContext.requireCurrent();
        int count = request.count() == null ? 5 : request.count();
        String tz = (request.timezone() == null || request.timezone().isBlank()) ? "UTC" : request.timezone();
        List<Instant> nextRuns = CronScheduleHelper.preview(request.cronExpression(), tz, Instant.now(), count);
        return Map.of(
                "cron_expression",
                CronScheduleHelper.normalizeExpression(request.cronExpression()),
                "timezone",
                tz,
                "next_runs",
                nextRuns);
    }

    @GetMapping
    public List<ScheduledTaskResponse> listTasks() {
        AuthenticatedUser user = AuthContext.requireCurrent();
        return schedulerService.listTasks(user.userId()).stream()
                .map(ScheduledTaskResponse::from)
                .toList();
    }

    @PostMapping
    public ScheduledTaskResponse createTask(@RequestBody CreateScheduledTaskRequest request) {
        AuthenticatedUser user = AuthContext.requireCurrent();
        if (request == null) {
            throw new WakerException(ErrorCode.INVALID_ARGUMENT, "Request body is required");
        }
        Long intervalSeconds =
                resolveIntervalSeconds(request.intervalSeconds(), request.intervalValue(), request.intervalUnit());
        ScheduledTaskRecord created = schedulerService.createTask(
                user.userId(),
                new TaskSchedulerService.CreateTaskCommand(
                        request.name(),
                        request.threadId(),
                        request.scheduleType(),
                        request.cronExpression(),
                        request.runAt(),
                        request.timezone(),
                        request.prompt(),
                        request.stopCondition(),
                        request.notificationConfig(),
                        intervalSeconds,
                        request.maxRuns(),
                        request.endAt()));
        return ScheduledTaskResponse.from(created);
    }

    @GetMapping("/{taskId}")
    public ScheduledTaskResponse getTask(@PathVariable("taskId") String taskId) {
        AuthenticatedUser user = AuthContext.requireCurrent();
        return ScheduledTaskResponse.from(schedulerService.getTask(user.userId(), taskId));
    }

    @PatchMapping("/{taskId}")
    public ScheduledTaskResponse updateTask(
            @PathVariable("taskId") String taskId, @RequestBody(required = false) Map<String, Object> body) {
        AuthenticatedUser user = AuthContext.requireCurrent();
        if (body == null || body.isEmpty()) {
            throw new WakerException(ErrorCode.INVALID_ARGUMENT, "Update payload must not be empty");
        }

        String name = body.containsKey("name") ? asString(body.get("name"), "name") : null;
        boolean hasThreadId = body.containsKey("thread_id");
        String threadId = hasThreadId ? asNullableString(body.get("thread_id"), "thread_id") : null;
        String scheduleType =
                body.containsKey("schedule_type") ? asString(body.get("schedule_type"), "schedule_type") : null;
        String cronExpression = body.containsKey("cron_expression")
                ? asNullableString(body.get("cron_expression"), "cron_expression")
                : null;

        boolean hasRunAt = body.containsKey("run_at");
        Instant runAt = hasRunAt ? parseOptionalInstant(body.get("run_at"), "run_at") : null;

        boolean hasInterval = body.containsKey("interval_seconds")
                || body.containsKey("every_seconds")
                || body.containsKey("interval_value")
                || body.containsKey("interval_unit");
        Long intervalSeconds = null;
        if (hasInterval) {
            Long directSeconds = body.containsKey("interval_seconds")
                    ? parseOptionalLong(body.get("interval_seconds"), "interval_seconds")
                    : parseOptionalLong(body.get("every_seconds"), "every_seconds");
            Long intervalValue = parseOptionalLong(body.get("interval_value"), "interval_value");
            String intervalUnit = asNullableString(body.get("interval_unit"), "interval_unit");
            intervalSeconds = resolveIntervalSeconds(directSeconds, intervalValue, intervalUnit);
        }

        String timezone = body.containsKey("timezone") ? asString(body.get("timezone"), "timezone") : null;
        String prompt = body.containsKey("prompt") ? asString(body.get("prompt"), "prompt") : null;

        boolean hasStopCondition = body.containsKey("stop_condition");
        String stopCondition = hasStopCondition ? asNullableString(body.get("stop_condition"), "stop_condition") : null;

        boolean hasMaxRuns = body.containsKey("max_runs");
        Integer maxRuns = hasMaxRuns ? parseOptionalInteger(body.get("max_runs"), "max_runs") : null;

        boolean hasEndAt = body.containsKey("end_at");
        Instant endAt = hasEndAt ? parseOptionalInstant(body.get("end_at"), "end_at") : null;

        boolean hasNotificationConfig = body.containsKey("notification_config");
        Map<String, Object> notificationConfig =
                hasNotificationConfig ? asNullableMap(body.get("notification_config")) : null;

        String status = body.containsKey("status") ? asNullableString(body.get("status"), "status") : null;

        ScheduledTaskRecord updated = schedulerService.updateTask(
                user.userId(),
                taskId,
                new TaskSchedulerService.UpdateTaskCommand(
                        name,
                        hasThreadId,
                        threadId,
                        scheduleType,
                        cronExpression,
                        hasRunAt,
                        runAt,
                        hasInterval,
                        intervalSeconds,
                        timezone,
                        prompt,
                        hasStopCondition,
                        stopCondition,
                        hasMaxRuns,
                        maxRuns,
                        hasEndAt,
                        endAt,
                        hasNotificationConfig,
                        notificationConfig,
                        status));
        return ScheduledTaskResponse.from(updated);
    }

    @PostMapping("/{taskId}/pause")
    public ScheduledTaskResponse pauseTask(@PathVariable("taskId") String taskId) {
        AuthenticatedUser user = AuthContext.requireCurrent();
        return ScheduledTaskResponse.from(schedulerService.pauseTask(user.userId(), taskId));
    }

    @PostMapping("/{taskId}/resume")
    public ScheduledTaskResponse resumeTask(@PathVariable("taskId") String taskId) {
        AuthenticatedUser user = AuthContext.requireCurrent();
        return ScheduledTaskResponse.from(schedulerService.resumeTask(user.userId(), taskId));
    }

    @PostMapping("/{taskId}/trigger")
    public ScheduledTaskRunResponse triggerTask(@PathVariable("taskId") String taskId) {
        AuthenticatedUser user = AuthContext.requireCurrent();
        return ScheduledTaskRunResponse.from(schedulerService.triggerManually(user.userId(), taskId));
    }

    @GetMapping("/{taskId}/runs")
    public List<ScheduledTaskRunResponse> listRuns(
            @PathVariable("taskId") String taskId, @RequestParam(name = "limit", defaultValue = "20") int limit) {
        AuthenticatedUser user = AuthContext.requireCurrent();
        return schedulerService.listRuns(user.userId(), taskId, limit).stream()
                .map(ScheduledTaskRunResponse::from)
                .toList();
    }

    @DeleteMapping("/{taskId}")
    public Map<String, Object> deleteTask(@PathVariable("taskId") String taskId) {
        AuthenticatedUser user = AuthContext.requireCurrent();
        schedulerService.deleteTask(user.userId(), taskId);
        return Map.of("status", "deleted", "task_id", taskId);
    }

    private static Long resolveIntervalSeconds(Long directSeconds, Long intervalValue, String intervalUnit) {
        if (directSeconds != null) {
            return directSeconds;
        }
        if (intervalValue == null) {
            return null;
        }
        if (intervalValue <= 0) {
            throw new WakerException(ErrorCode.INVALID_ARGUMENT, "interval_value must be positive");
        }
        String unit = (intervalUnit == null || intervalUnit.isBlank())
                ? "seconds"
                : intervalUnit.trim().toLowerCase(Locale.ROOT);
        long multiplier =
                switch (unit) {
                    case "s", "sec", "second", "seconds" -> 1L;
                    case "m", "min", "minute", "minutes" -> 60L;
                    case "h", "hr", "hour", "hours" -> 3600L;
                    default -> throw new WakerException(
                            ErrorCode.INVALID_ARGUMENT, "Unsupported interval_unit: " + intervalUnit);
                };
        try {
            return Math.multiplyExact(intervalValue, multiplier);
        } catch (ArithmeticException ex) {
            throw new WakerException(ErrorCode.INVALID_ARGUMENT, "interval value overflow", ex);
        }
    }

    private static String asString(Object raw, String field) {
        if (raw == null) {
            return "";
        }
        if (raw instanceof String s) {
            return s;
        }
        throw new WakerException(ErrorCode.INVALID_ARGUMENT, field + " must be a string");
    }

    private static String asNullableString(Object raw, String field) {
        if (raw == null) {
            return null;
        }
        if (raw instanceof String s) {
            return s.isBlank() ? null : s;
        }
        throw new WakerException(ErrorCode.INVALID_ARGUMENT, field + " must be a string");
    }

    private static Integer parseOptionalInteger(Object raw, String field) {
        if (raw == null) {
            return null;
        }
        if (raw instanceof Number n) {
            double dv = n.doubleValue();
            if (!Double.isFinite(dv) || Math.floor(dv) != dv) {
                throw new WakerException(ErrorCode.INVALID_ARGUMENT, field + " must be an integer");
            }
            return n.intValue();
        }
        if (raw instanceof String s) {
            if (s.isBlank()) {
                return null;
            }
            try {
                return Integer.parseInt(s.trim());
            } catch (NumberFormatException ex) {
                throw new WakerException(ErrorCode.INVALID_ARGUMENT, field + " must be an integer", ex);
            }
        }
        throw new WakerException(ErrorCode.INVALID_ARGUMENT, field + " must be an integer");
    }

    private static Long parseOptionalLong(Object raw, String field) {
        if (raw == null) {
            return null;
        }
        if (raw instanceof Number n) {
            double dv = n.doubleValue();
            if (!Double.isFinite(dv) || Math.floor(dv) != dv) {
                throw new WakerException(ErrorCode.INVALID_ARGUMENT, field + " must be an integer");
            }
            return n.longValue();
        }
        if (raw instanceof String s) {
            if (s.isBlank()) {
                return null;
            }
            try {
                return Long.parseLong(s.trim());
            } catch (NumberFormatException ex) {
                throw new WakerException(ErrorCode.INVALID_ARGUMENT, field + " must be an integer", ex);
            }
        }
        throw new WakerException(ErrorCode.INVALID_ARGUMENT, field + " must be an integer");
    }

    private static Instant parseOptionalInstant(Object raw, String field) {
        if (raw == null) {
            return null;
        }
        if (raw instanceof Instant instant) {
            return instant;
        }
        if (raw instanceof String s) {
            if (s.isBlank()) {
                return null;
            }
            try {
                return Instant.parse(s.trim());
            } catch (Exception ex) {
                throw new WakerException(ErrorCode.INVALID_ARGUMENT, field + " must be an ISO-8601 timestamp", ex);
            }
        }
        throw new WakerException(ErrorCode.INVALID_ARGUMENT, field + " must be an ISO-8601 timestamp");
    }

    @SuppressWarnings("unchecked")
    private static Map<String, Object> asNullableMap(Object raw) {
        if (raw == null) {
            return null;
        }
        if (raw instanceof Map<?, ?> m) {
            Map<String, Object> copy = new LinkedHashMap<>();
            for (Map.Entry<?, ?> e : m.entrySet()) {
                if (e.getKey() != null) {
                    copy.put(e.getKey().toString(), e.getValue());
                }
            }
            return copy;
        }
        throw new WakerException(ErrorCode.INVALID_ARGUMENT, "notification_config must be a JSON object");
    }

    public record PreviewCronRequest(
            @JsonProperty("cron_expression") String cronExpression, String timezone, Integer count) {}

    public record CreateScheduledTaskRequest(
            String name,
            @JsonProperty("thread_id") String threadId,
            @JsonProperty("schedule_type") String scheduleType,
            @JsonProperty("cron_expression") String cronExpression,
            @JsonProperty("run_at") Instant runAt,
            @JsonProperty("interval_seconds") @JsonAlias("every_seconds") Long intervalSeconds,
            @JsonProperty("interval_value") Long intervalValue,
            @JsonProperty("interval_unit") String intervalUnit,
            String timezone,
            String prompt,
            @JsonProperty("stop_condition") String stopCondition,
            @JsonProperty("max_runs") Integer maxRuns,
            @JsonProperty("end_at") Instant endAt,
            @JsonProperty("notification_config") Map<String, Object> notificationConfig) {}

    public record ScheduledTaskResponse(
            String id,
            @JsonProperty("user_id") String userId,
            @JsonProperty("thread_id") String threadId,
            String name,
            @JsonProperty("schedule_type") String scheduleType,
            @JsonProperty("cron_expression") String cronExpression,
            @JsonProperty("run_at") Instant runAt,
            @JsonProperty("interval_seconds") Long intervalSeconds,
            String timezone,
            String prompt,
            @JsonProperty("stop_condition") String stopCondition,
            @JsonProperty("max_runs") Integer maxRuns,
            @JsonProperty("end_at") Instant endAt,
            @JsonProperty("run_count") int runCount,
            @JsonProperty("notification_config") Map<String, Object> notificationConfig,
            String status,
            @JsonProperty("last_run_at") Instant lastRunAt,
            @JsonProperty("next_run_at") Instant nextRunAt,
            @JsonProperty("created_at") Instant createdAt,
            @JsonProperty("updated_at") Instant updatedAt) {

        static ScheduledTaskResponse from(ScheduledTaskRecord r) {
            Map<String, Object> config = TaskSchedulerService.parseNotificationConfig(r.notificationConfigJson());
            return new ScheduledTaskResponse(
                    r.id(),
                    r.userId(),
                    r.threadId(),
                    r.name(),
                    r.scheduleType(),
                    r.cronExpression(),
                    r.runAt(),
                    TaskSchedulerService.extractIntervalSeconds(r.notificationConfigJson()),
                    r.timezone(),
                    r.prompt(),
                    r.stopCondition(),
                    TaskSchedulerService.extractMaxRuns(r.notificationConfigJson()),
                    TaskSchedulerService.extractEndAt(r.notificationConfigJson()),
                    TaskSchedulerService.extractRunCount(r.notificationConfigJson()),
                    config,
                    r.status(),
                    r.lastRunAt(),
                    r.nextRunAt(),
                    r.createdAt(),
                    r.updatedAt());
        }
    }

    public record ScheduledTaskRunResponse(
            String id,
            @JsonProperty("task_id") String taskId,
            @JsonProperty("trigger_type") String triggerType,
            String status,
            @JsonProperty("output_summary") String outputSummary,
            @JsonProperty("error_message") String errorMessage,
            @JsonProperty("stop_triggered") boolean stopTriggered,
            @JsonProperty("started_at") Instant startedAt,
            @JsonProperty("finished_at") Instant finishedAt) {

        static ScheduledTaskRunResponse from(ScheduledTaskRunRecord r) {
            return new ScheduledTaskRunResponse(
                    r.id(),
                    r.taskId(),
                    r.triggerType(),
                    r.status(),
                    r.outputSummary(),
                    r.errorMessage(),
                    r.stopTriggered(),
                    r.startedAt(),
                    r.finishedAt());
        }
    }
}
