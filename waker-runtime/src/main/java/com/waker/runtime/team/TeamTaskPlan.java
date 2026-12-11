package com.waker.runtime.team;

import com.waker.common.limiter.PriorityLlmLimiter;
import java.util.List;

/**
 * Execution plan for a multi-employee collaborative task with DAG dependencies and independent peer review.
 */
public record TeamTaskPlan(
        String taskId,
        String sessionId,
        String userId,
        String title,
        String objective,
        String coordinatorEmployeeId,
        List<TeamSubtaskSpec> subtasks,
        int maxReviewRounds,
        PriorityLlmLimiter.Priority priority) {

    public static final int DEFAULT_MAX_REVIEW_ROUNDS = 2;

    public TeamTaskPlan {
        taskId = (taskId == null || taskId.isBlank()) ? null : taskId.trim();
        sessionId = (sessionId == null || sessionId.isBlank()) ? null : sessionId.trim();
        userId = (userId == null || userId.isBlank()) ? "system" : userId.trim();
        title = title == null ? "" : title.trim();
        objective = objective == null ? "" : objective.trim();
        coordinatorEmployeeId = (coordinatorEmployeeId == null || coordinatorEmployeeId.isBlank())
                ? null
                : coordinatorEmployeeId.trim();
        subtasks = subtasks == null ? List.of() : List.copyOf(subtasks);
        maxReviewRounds = maxReviewRounds <= 0 ? DEFAULT_MAX_REVIEW_ROUNDS : Math.min(maxReviewRounds, 5);
        priority = priority == null ? PriorityLlmLimiter.Priority.FOREGROUND : priority;
    }
}
