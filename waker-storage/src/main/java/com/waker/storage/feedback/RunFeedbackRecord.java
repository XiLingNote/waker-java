package com.waker.storage.feedback;

import java.time.Instant;

/**
 * Persistent record for thumbs-up/down user feedback on a run ({@code run_feedback}).
 */
public record RunFeedbackRecord(
        String id,
        String runId,
        String threadId,
        String userId,
        String messageId,
        int rating,
        String comment,
        Instant createdAt,
        Instant updatedAt) {}
