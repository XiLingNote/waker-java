package com.waker.runtime.team;

import java.util.List;

/**
 * Declarative specification for a subtask within a {@link TeamTaskPlan}.
 */
public record TeamSubtaskSpec(
        String subtaskId,
        String title,
        String description,
        String assigneeEmployeeId,
        String reviewerEmployeeId,
        List<String> dependsOn,
        List<String> acceptanceCriteria,
        boolean requireReview) {

    public TeamSubtaskSpec {
        subtaskId = (subtaskId == null || subtaskId.isBlank()) ? null : subtaskId.trim();
        title = title == null ? "" : title.trim();
        description = description == null ? "" : description.trim();
        assigneeEmployeeId =
                (assigneeEmployeeId == null || assigneeEmployeeId.isBlank()) ? null : assigneeEmployeeId.trim();
        reviewerEmployeeId =
                (reviewerEmployeeId == null || reviewerEmployeeId.isBlank()) ? null : reviewerEmployeeId.trim();
        dependsOn = dependsOn == null ? List.of() : List.copyOf(dependsOn);
        acceptanceCriteria = acceptanceCriteria == null ? List.of() : List.copyOf(acceptanceCriteria);
    }

    public static TeamSubtaskSpec of(
            String title, String description, String assigneeEmployeeId, String reviewerEmployeeId) {
        return new TeamSubtaskSpec(
                null, title, description, assigneeEmployeeId, reviewerEmployeeId, List.of(), List.of(), true);
    }

    public static TeamSubtaskSpec of(
            String title,
            String description,
            String assigneeEmployeeId,
            String reviewerEmployeeId,
            List<String> dependsOn) {
        return new TeamSubtaskSpec(
                null, title, description, assigneeEmployeeId, reviewerEmployeeId, dependsOn, List.of(), true);
    }
}
