package com.waker.runtime.team;

import java.time.Instant;
import java.util.List;

/**
 * Structured output of an independent peer review round executed in an isolated {@code reviewSessionId}.
 */
public record PeerReviewResult(
        PeerReviewVerdict verdict,
        int score,
        List<String> issues,
        String comment,
        String reviewerEmployeeId,
        String reviewSessionId,
        int round,
        Instant reviewedAt) {

    public PeerReviewResult {
        verdict = verdict == null ? PeerReviewVerdict.CHANGES_REQUESTED : verdict;
        score = Math.max(0, Math.min(100, score));
        issues = issues == null ? List.of() : List.copyOf(issues);
        comment = comment == null ? "" : comment;
    }

    public boolean isApproved() {
        return verdict == PeerReviewVerdict.APPROVED;
    }
}
