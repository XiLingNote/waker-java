package com.waker.runtime.team;

import com.waker.common.error.ErrorCode;
import com.waker.common.error.WakerException;
import com.waker.runtime.employee.DigitalEmployeeProfile;
import com.waker.runtime.employee.DigitalEmployeeRegistry;
import java.util.Comparator;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Objects;
import java.util.Set;

/**
 * Enforces the anti-self-review invariant: an assignee employee may never review their own work.
 * When a reviewer is not explicitly requested, selects the most complementary enabled digital employee
 * based on role complementarity, skill coverage, and tool perspective.
 */
public final class IndependentReviewerSelector {

    private static final List<String> REVIEW_ORIENTED_KEYWORDS =
            List.of("review", "audit", "qa", "security", "compliance", "research", "analyst", "critic", "ops", "sre");

    private final DigitalEmployeeRegistry employeeRegistry;

    public IndependentReviewerSelector(DigitalEmployeeRegistry employeeRegistry) {
        this.employeeRegistry = Objects.requireNonNull(employeeRegistry, "employeeRegistry must not be null");
    }

    public DigitalEmployeeProfile selectReviewer(
            String assigneeEmployeeId, String requestedReviewerId, TeamSubtaskSpec subtask) {
        if (assigneeEmployeeId == null || assigneeEmployeeId.isBlank()) {
            throw new WakerException(ErrorCode.INVALID_ARGUMENT, "assigneeEmployeeId must not be blank");
        }
        String cleanAssigneeId = assigneeEmployeeId.trim();

        if (requestedReviewerId != null && !requestedReviewerId.isBlank()) {
            String cleanReviewerId = requestedReviewerId.trim();
            if (cleanReviewerId.equals(cleanAssigneeId)) {
                throw new WakerException(
                        ErrorCode.CONFLICT,
                        "Self-review is strictly forbidden: assignee and reviewer cannot be the same employee ("
                                + cleanAssigneeId
                                + ")");
            }
            DigitalEmployeeProfile requested = employeeRegistry
                    .findById(cleanReviewerId)
                    .orElseThrow(() -> new WakerException(
                            ErrorCode.NOT_FOUND, "Requested reviewer employee not found: " + cleanReviewerId));
            if (!requested.enabled()) {
                throw new WakerException(
                        ErrorCode.INVALID_ARGUMENT, "Requested reviewer employee is disabled: " + cleanReviewerId);
            }
            return requested;
        }

        DigitalEmployeeProfile assigneeProfile =
                employeeRegistry.findById(cleanAssigneeId).orElse(null);

        List<DigitalEmployeeProfile> candidates = employeeRegistry.findEnabled().stream()
                .filter(p -> !p.employeeId().equals(cleanAssigneeId))
                .toList();

        if (candidates.isEmpty()) {
            throw new WakerException(
                    ErrorCode.CONFLICT,
                    "No independent reviewer available other than assignee '"
                            + cleanAssigneeId
                            + "'; self-review fallback is strictly forbidden");
        }

        String contextText = buildContextText(subtask);
        return candidates.stream()
                .sorted(Comparator.comparingInt(
                                (DigitalEmployeeProfile c) -> -scoreReviewer(c, assigneeProfile, contextText))
                        .thenComparing(DigitalEmployeeProfile::employeeId))
                .findFirst()
                .orElseThrow();
    }

    private static int scoreReviewer(
            DigitalEmployeeProfile candidate, DigitalEmployeeProfile assignee, String contextText) {
        int score = 0;

        if (assignee != null && !candidate.role().equalsIgnoreCase(assignee.role())) {
            score += 10;
        }

        Set<String> assigneeSkills = assignee == null ? Set.of() : normalizeTokens(assignee.skills());
        for (String skill : candidate.skills()) {
            String cleanSkill = skill.toLowerCase(Locale.ROOT);
            if (!assigneeSkills.contains(cleanSkill)) {
                score += 4;
            }
            if (!contextText.isEmpty() && contextText.contains(cleanSkill)) {
                score += 6;
            }
        }

        Set<String> assigneeTools = assignee == null ? Set.of() : normalizeTokens(assignee.allowedTools());
        for (String tool : candidate.allowedTools()) {
            if (!assigneeTools.contains(tool.toLowerCase(Locale.ROOT))) {
                score += 2;
            }
        }

        String candidateDesc = (candidate.role() + " " + candidate.systemPrompt()).toLowerCase(Locale.ROOT);
        for (String kw : REVIEW_ORIENTED_KEYWORDS) {
            if (candidateDesc.contains(kw)) {
                score += 3;
            }
        }

        if (!contextText.isEmpty()) {
            for (String token : candidate.role().toLowerCase(Locale.ROOT).split("[^a-z0-9]+")) {
                if (token.length() >= 3 && contextText.contains(token)) {
                    score += 3;
                }
            }
        }
        return score;
    }

    private static String buildContextText(TeamSubtaskSpec subtask) {
        if (subtask == null) {
            return "";
        }
        StringBuilder sb = new StringBuilder();
        sb.append(subtask.title()).append(' ').append(subtask.description());
        if (!subtask.acceptanceCriteria().isEmpty()) {
            sb.append(' ').append(String.join(" ", subtask.acceptanceCriteria()));
        }
        return sb.toString().toLowerCase(Locale.ROOT);
    }

    private static Set<String> normalizeTokens(List<String> values) {
        Set<String> set = new HashSet<>();
        for (String val : values) {
            if (val != null && !val.isBlank()) {
                set.add(val.trim().toLowerCase(Locale.ROOT));
            }
        }
        return set;
    }
}
