package com.waker.storage.feedback;

import java.util.List;
import java.util.Optional;

/**
 * Repository contract for run-level user feedback ({@code run_feedback}).
 */
public interface RunFeedbackRepository {

    void create(RunFeedbackRecord feedback);

    Optional<RunFeedbackRecord> findByThreadRunAndUser(String threadId, String runId, String userId);

    int updateRatingAndComment(String id, int rating, String comment);

    List<RunFeedbackRecord> listByThreadAndRun(String threadId, String runId);

    int deleteByThreadRunAndUser(String threadId, String runId, String userId);

    int deleteByIdAndUser(String id, String threadId, String runId, String userId);
}
