package com.waker.runtime.team;

import java.time.Instant;
import java.util.List;

/**
 * Complete view of a collaborative team task including subtasks, handoffs, and execution timeline.
 */
public record TeamExecutionResult(
        String taskId,
        String sessionId,
        String userId,
        String title,
        String objective,
        String coordinatorEmployeeId,
        TeamTaskStatus status,
        String summary,
        List<TeamSubtaskResult> subtasks,
        List<TeamHandoffRecord> handoffs,
        List<TeamTimelineItem> timeline,
        Instant createdAt,
        Instant updatedAt) {

    public TeamExecutionResult {
        summary = summary == null ? "" : summary;
        subtasks = subtasks == null ? List.of() : List.copyOf(subtasks);
        handoffs = handoffs == null ? List.of() : List.copyOf(handoffs);
        timeline = timeline == null ? List.of() : List.copyOf(timeline);
    }
}
