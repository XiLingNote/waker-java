package com.waker.server.team;

import com.fasterxml.jackson.annotation.JsonAlias;
import com.fasterxml.jackson.annotation.JsonProperty;
import com.waker.common.error.ErrorCode;
import com.waker.common.error.WakerException;
import com.waker.common.limiter.PriorityLlmLimiter;
import com.waker.runtime.team.EmployeeTeamOrchestrator;
import com.waker.runtime.team.PeerReviewResult;
import com.waker.runtime.team.TeamExecutionResult;
import com.waker.runtime.team.TeamHandoffRecord;
import com.waker.runtime.team.TeamSubtaskResult;
import com.waker.runtime.team.TeamSubtaskSpec;
import com.waker.runtime.team.TeamTaskPlan;
import com.waker.runtime.team.TeamTimelineItem;
import com.waker.server.auth.AuthContext;
import com.waker.server.auth.AuthenticatedUser;
import java.time.Instant;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

/**
 * REST endpoints for multi-employee DAG collaboration and anti-self-review peer verification ({@code /api/teams}).
 */
@RestController
@RequestMapping("/api/teams")
public final class TeamCollaborationController {

    private final EmployeeTeamOrchestrator teamOrchestrator;

    public TeamCollaborationController(EmployeeTeamOrchestrator teamOrchestrator) {
        this.teamOrchestrator = Objects.requireNonNull(teamOrchestrator, "teamOrchestrator must not be null");
    }

    @PostMapping("/tasks")
    public TeamTaskResponse createAndExecuteTask(@RequestBody CreateTeamTaskRequest request) {
        AuthenticatedUser user = AuthContext.requireCurrent();
        if (request == null) {
            throw new WakerException(ErrorCode.INVALID_ARGUMENT, "Request body is required");
        }
        List<TeamSubtaskSpec> subtaskSpecs = request.subtasks() == null
                ? List.of()
                : request.subtasks().stream().map(SubtaskRequest::toSpec).toList();
        TeamTaskPlan plan = new TeamTaskPlan(
                request.taskId(),
                request.sessionId(),
                user.userId(),
                request.title(),
                request.objective(),
                request.coordinatorEmployeeId(),
                subtaskSpecs,
                request.maxReviewRounds() == null ? TeamTaskPlan.DEFAULT_MAX_REVIEW_ROUNDS : request.maxReviewRounds(),
                parsePriority(request.priority()));
        return TeamTaskResponse.from(teamOrchestrator.executePlan(plan));
    }

    @GetMapping("/tasks")
    public Map<String, Object> listTasks() {
        AuthenticatedUser user = AuthContext.requireCurrent();
        List<TeamTaskResponse> tasks = teamOrchestrator.listTasks(user.userId(), user.isAdmin()).stream()
                .map(TeamTaskResponse::from)
                .toList();
        return Map.of("tasks", tasks, "total", tasks.size());
    }

    @GetMapping("/tasks/{taskId}")
    public TeamTaskResponse getTask(@PathVariable("taskId") String taskId) {
        AuthenticatedUser user = AuthContext.requireCurrent();
        return TeamTaskResponse.from(teamOrchestrator.requireTask(taskId, user.userId(), user.isAdmin()));
    }

    @PostMapping("/review")
    public PeerReviewResponse peerReview(@RequestBody PeerReviewRequest request) {
        AuthContext.requireCurrent();
        if (request == null) {
            throw new WakerException(ErrorCode.INVALID_ARGUMENT, "Request body is required");
        }
        PeerReviewResult result = teamOrchestrator.reviewArtifact(
                request.taskId(),
                request.subtaskId(),
                request.assigneeEmployeeId(),
                request.reviewerEmployeeId(),
                request.objective(),
                request.acceptanceCriteria(),
                request.artifact(),
                parsePriority(request.priority()));
        return PeerReviewResponse.from(result);
    }

    private static PriorityLlmLimiter.Priority parsePriority(String raw) {
        if (raw == null || raw.isBlank()) {
            return PriorityLlmLimiter.Priority.FOREGROUND;
        }
        try {
            return PriorityLlmLimiter.Priority.valueOf(raw.trim().toUpperCase(Locale.ROOT));
        } catch (IllegalArgumentException ex) {
            throw new WakerException(ErrorCode.INVALID_ARGUMENT, "Unsupported priority: " + raw);
        }
    }

    public record CreateTeamTaskRequest(
            @JsonProperty("task_id") @JsonAlias("taskId") String taskId,
            @JsonProperty("session_id") @JsonAlias("sessionId") String sessionId,
            String title,
            String objective,
            @JsonProperty("coordinator_employee_id") @JsonAlias("coordinatorEmployeeId") String coordinatorEmployeeId,
            List<SubtaskRequest> subtasks,
            @JsonProperty("max_review_rounds") @JsonAlias("maxReviewRounds") Integer maxReviewRounds,
            String priority) {}

    public record SubtaskRequest(
            @JsonProperty("subtask_id") @JsonAlias("subtaskId") String subtaskId,
            String title,
            String description,
            @JsonProperty("assignee_employee_id") @JsonAlias("assigneeEmployeeId") String assigneeEmployeeId,
            @JsonProperty("reviewer_employee_id") @JsonAlias("reviewerEmployeeId") String reviewerEmployeeId,
            @JsonProperty("depends_on") @JsonAlias("dependsOn") List<String> dependsOn,
            @JsonProperty("acceptance_criteria") @JsonAlias("acceptanceCriteria") List<String> acceptanceCriteria,
            @JsonProperty("require_review") @JsonAlias("requireReview") Boolean requireReview) {

        TeamSubtaskSpec toSpec() {
            return new TeamSubtaskSpec(
                    subtaskId,
                    title,
                    description,
                    assigneeEmployeeId,
                    reviewerEmployeeId,
                    dependsOn,
                    acceptanceCriteria,
                    requireReview == null || requireReview);
        }
    }

    public record PeerReviewRequest(
            @JsonProperty("task_id") @JsonAlias("taskId") String taskId,
            @JsonProperty("subtask_id") @JsonAlias("subtaskId") String subtaskId,
            @JsonProperty("assignee_employee_id") @JsonAlias("assigneeEmployeeId") String assigneeEmployeeId,
            @JsonProperty("reviewer_employee_id") @JsonAlias("reviewerEmployeeId") String reviewerEmployeeId,
            String objective,
            @JsonProperty("acceptance_criteria") @JsonAlias("acceptanceCriteria") String acceptanceCriteria,
            @JsonAlias({"output", "output_summary"}) String artifact,
            String priority) {}

    public record PeerReviewResponse(
            String verdict,
            int score,
            List<String> issues,
            String comment,
            @JsonProperty("reviewer_employee_id") String reviewerEmployeeId,
            @JsonProperty("review_session_id") String reviewSessionId,
            int round,
            @JsonProperty("reviewed_at") Instant reviewedAt) {

        static PeerReviewResponse from(PeerReviewResult r) {
            return new PeerReviewResponse(
                    r.verdict().name(),
                    r.score(),
                    r.issues(),
                    r.comment(),
                    r.reviewerEmployeeId(),
                    r.reviewSessionId(),
                    r.round(),
                    r.reviewedAt());
        }
    }

    public record SubtaskResponse(
            @JsonProperty("subtask_id") String subtaskId,
            String title,
            String description,
            @JsonProperty("assignee_employee_id") String assigneeEmployeeId,
            @JsonProperty("reviewer_employee_id") String reviewerEmployeeId,
            String status,
            @JsonProperty("depends_on") List<String> dependsOn,
            @JsonProperty("sub_session_id") String subSessionId,
            @JsonProperty("output_summary") String outputSummary,
            @JsonProperty("latest_review") PeerReviewResponse latestReview,
            @JsonProperty("review_history") List<PeerReviewResponse> reviewHistory,
            @JsonProperty("review_rounds") int reviewRounds,
            @JsonProperty("order_index") int orderIndex,
            @JsonProperty("started_at") Instant startedAt,
            @JsonProperty("completed_at") Instant completedAt) {

        static SubtaskResponse from(TeamSubtaskResult s) {
            return new SubtaskResponse(
                    s.subtaskId(),
                    s.title(),
                    s.description(),
                    s.assigneeEmployeeId(),
                    s.reviewerEmployeeId(),
                    s.status().name(),
                    s.dependsOn(),
                    s.subSessionId(),
                    s.outputSummary(),
                    s.latestReview() == null ? null : PeerReviewResponse.from(s.latestReview()),
                    s.reviewHistory().stream().map(PeerReviewResponse::from).toList(),
                    s.reviewRounds(),
                    s.orderIndex(),
                    s.startedAt(),
                    s.completedAt());
        }
    }

    public record HandoffResponse(
            @JsonProperty("handoff_id") String handoffId,
            @JsonProperty("task_id") String taskId,
            @JsonProperty("subtask_id") String subtaskId,
            @JsonProperty("from_employee_id") String fromEmployeeId,
            @JsonProperty("to_employee_id") String toEmployeeId,
            @JsonProperty("handoff_type") String handoffType,
            Map<String, Object> payload,
            @JsonProperty("created_at") Instant createdAt) {

        static HandoffResponse from(TeamHandoffRecord h) {
            return new HandoffResponse(
                    h.handoffId(),
                    h.taskId(),
                    h.subtaskId(),
                    h.fromEmployeeId(),
                    h.toEmployeeId(),
                    h.handoffType().name(),
                    h.payload(),
                    h.createdAt());
        }
    }

    public record TimelineResponse(
            Instant timestamp, String kind, String actor, String summary, Map<String, Object> details) {

        static TimelineResponse from(TeamTimelineItem item) {
            return new TimelineResponse(item.timestamp(), item.kind(), item.actor(), item.summary(), item.details());
        }
    }

    public record TeamTaskResponse(
            @JsonProperty("task_id") String taskId,
            @JsonProperty("session_id") String sessionId,
            @JsonProperty("user_id") String userId,
            String title,
            String objective,
            @JsonProperty("coordinator_employee_id") String coordinatorEmployeeId,
            String status,
            String summary,
            List<SubtaskResponse> subtasks,
            List<HandoffResponse> handoffs,
            List<TimelineResponse> timeline,
            @JsonProperty("created_at") Instant createdAt,
            @JsonProperty("updated_at") Instant updatedAt) {

        static TeamTaskResponse from(TeamExecutionResult r) {
            return new TeamTaskResponse(
                    r.taskId(),
                    r.sessionId(),
                    r.userId(),
                    r.title(),
                    r.objective(),
                    r.coordinatorEmployeeId(),
                    r.status().name(),
                    r.summary(),
                    r.subtasks().stream().map(SubtaskResponse::from).toList(),
                    r.handoffs().stream().map(HandoffResponse::from).toList(),
                    r.timeline().stream().map(TimelineResponse::from).toList(),
                    r.createdAt(),
                    r.updatedAt());
        }
    }
}
