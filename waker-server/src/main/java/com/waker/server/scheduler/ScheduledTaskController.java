package com.waker.server.scheduler;

import com.fasterxml.jackson.annotation.JsonProperty;
import com.waker.runtime.scheduler.CronScheduleHelper;
import com.waker.runtime.scheduler.TaskSchedulerService;
import com.waker.server.auth.AuthContext;
import com.waker.server.auth.AuthenticatedUser;
import com.waker.storage.scheduler.ScheduledTaskRecord;
import com.waker.storage.scheduler.ScheduledTaskRunRecord;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

/**
 * REST endpoints for scheduled tasks: cron preview, CRUD, pause/resume/manual trigger, and run history.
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
                        request.notificationConfig()));
        return ScheduledTaskResponse.from(created);
    }

    @GetMapping("/{taskId}")
    public ScheduledTaskResponse getTask(@PathVariable("taskId") String taskId) {
        AuthenticatedUser user = AuthContext.requireCurrent();
        return ScheduledTaskResponse.from(schedulerService.getTask(user.userId(), taskId));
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

    public record PreviewCronRequest(
            @JsonProperty("cron_expression") String cronExpression, String timezone, Integer count) {}

    public record CreateScheduledTaskRequest(
            String name,
            @JsonProperty("thread_id") String threadId,
            @JsonProperty("schedule_type") String scheduleType,
            @JsonProperty("cron_expression") String cronExpression,
            @JsonProperty("run_at") Instant runAt,
            String timezone,
            String prompt,
            @JsonProperty("stop_condition") String stopCondition,
            @JsonProperty("notification_config") Map<String, Object> notificationConfig) {}

    public record ScheduledTaskResponse(
            String id,
            @JsonProperty("user_id") String userId,
            @JsonProperty("thread_id") String threadId,
            String name,
            @JsonProperty("schedule_type") String scheduleType,
            @JsonProperty("cron_expression") String cronExpression,
            @JsonProperty("run_at") Instant runAt,
            String timezone,
            String prompt,
            @JsonProperty("stop_condition") String stopCondition,
            String status,
            @JsonProperty("last_run_at") Instant lastRunAt,
            @JsonProperty("next_run_at") Instant nextRunAt,
            @JsonProperty("created_at") Instant createdAt,
            @JsonProperty("updated_at") Instant updatedAt) {

        static ScheduledTaskResponse from(ScheduledTaskRecord r) {
            return new ScheduledTaskResponse(
                    r.id(),
                    r.userId(),
                    r.threadId(),
                    r.name(),
                    r.scheduleType(),
                    r.cronExpression(),
                    r.runAt(),
                    r.timezone(),
                    r.prompt(),
                    r.stopCondition(),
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
