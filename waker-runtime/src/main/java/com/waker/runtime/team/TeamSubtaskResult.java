package com.waker.runtime.team;

import java.time.Instant;
import java.util.List;

/**
 * Outcome and review audit trail for a single subtask executed in an isolated {@code subSessionId}.
 */
public record TeamSubtaskResult(
        String subtaskId,
        String title,
        String description,
        String assigneeEmployeeId,
        String reviewerEmployeeId,
        TeamSubtaskStatus status,
        List<String> dependsOn,
        String subSessionId,
        String outputSummary,
        PeerReviewResult latestReview,
        List<PeerReviewResult> reviewHistory,
        int reviewRounds,
        int orderIndex,
        Instant startedAt,
        Instant completedAt) {

    public TeamSubtaskResult {
        dependsOn = dependsOn == null ? List.of() : List.copyOf(dependsOn);
        outputSummary = outputSummary == null ? "" : outputSummary;
        reviewHistory = reviewHistory == null ? List.of() : List.copyOf(reviewHistory);
    }
}
