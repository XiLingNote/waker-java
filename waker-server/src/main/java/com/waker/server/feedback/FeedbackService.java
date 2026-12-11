package com.waker.server.feedback;

import com.waker.common.error.ErrorCode;
import com.waker.common.error.WakerException;
import com.waker.server.workspace.ThreadWorkspaceAccessService;
import com.waker.server.workspace.WorkspaceFileStore;
import com.waker.storage.feedback.RunFeedbackRecord;
import com.waker.storage.feedback.RunFeedbackRepository;
import java.time.Instant;
import java.util.List;
import java.util.Objects;
import java.util.Optional;
import java.util.UUID;
import org.springframework.stereotype.Service;

/**
 * Manages run-level user feedback (upsert, create, list, aggregated stats, and deletion) with per-user thread isolation.
 */
@Service
public final class FeedbackService {

    private final ThreadWorkspaceAccessService threadAccess;
    private final WorkspaceFileStore fileStore;
    private final RunFeedbackRepository feedbackRepository;

    public FeedbackService(
            ThreadWorkspaceAccessService threadAccess,
            WorkspaceFileStore fileStore,
            RunFeedbackRepository feedbackRepository) {
        this.threadAccess = Objects.requireNonNull(threadAccess, "threadAccess must not be null");
        this.fileStore = Objects.requireNonNull(fileStore, "fileStore must not be null");
        this.feedbackRepository = Objects.requireNonNull(feedbackRepository, "feedbackRepository must not be null");
    }

    public RunFeedbackRecord upsert(String threadId, String runId, String userId, int rating, String comment) {
        validateRating(rating);
        String validRunId = validateRunId(runId);
        threadAccess.ensureOwnedThread(threadId, userId);
        Optional<RunFeedbackRecord> existing = feedbackRepository.findByThreadRunAndUser(threadId, validRunId, userId);
        if (existing.isPresent()) {
            feedbackRepository.updateRatingAndComment(existing.get().id(), rating, comment);
            return feedbackRepository
                    .findByThreadRunAndUser(threadId, validRunId, userId)
                    .orElse(existing.get());
        }
        return insertNew(threadId, validRunId, userId, null, rating, comment);
    }

    public RunFeedbackRecord create(
            String threadId, String runId, String userId, String messageId, int rating, String comment) {
        validateRating(rating);
        String validRunId = validateRunId(runId);
        threadAccess.ensureOwnedThread(threadId, userId);
        if (feedbackRepository
                .findByThreadRunAndUser(threadId, validRunId, userId)
                .isPresent()) {
            throw new WakerException(ErrorCode.CONFLICT, "Feedback already exists for this run");
        }
        return insertNew(threadId, validRunId, userId, messageId, rating, comment);
    }

    public List<RunFeedbackRecord> list(String threadId, String runId, String userId) {
        String validRunId = validateRunId(runId);
        threadAccess.checkReadableIfExists(threadId, userId);
        return feedbackRepository.listByThreadAndRun(threadId, validRunId);
    }

    public FeedbackStats stats(String threadId, String runId, String userId) {
        List<RunFeedbackRecord> rows = list(threadId, runId, userId);
        int positive = 0;
        int negative = 0;
        for (RunFeedbackRecord r : rows) {
            if (r.rating() > 0) {
                positive++;
            } else if (r.rating() < 0) {
                negative++;
            }
        }
        return new FeedbackStats(runId, rows.size(), positive, negative);
    }

    public void deleteForRun(String threadId, String runId, String userId) {
        String validRunId = validateRunId(runId);
        threadAccess.checkReadableIfExists(threadId, userId);
        int deleted = feedbackRepository.deleteByThreadRunAndUser(threadId, validRunId, userId);
        if (deleted == 0) {
            throw new WakerException(ErrorCode.NOT_FOUND, "Feedback not found");
        }
    }

    public void deleteById(String threadId, String runId, String feedbackId, String userId) {
        String validRunId = validateRunId(runId);
        threadAccess.checkReadableIfExists(threadId, userId);
        int deleted = feedbackRepository.deleteByIdAndUser(feedbackId, threadId, validRunId, userId);
        if (deleted == 0) {
            throw new WakerException(ErrorCode.NOT_FOUND, "Feedback not found");
        }
    }

    private RunFeedbackRecord insertNew(
            String threadId, String runId, String userId, String messageId, int rating, String comment) {
        Instant now = Instant.now();
        RunFeedbackRecord record = new RunFeedbackRecord(
                UUID.randomUUID().toString(), runId, threadId, userId, messageId, rating, comment, now, now);
        feedbackRepository.create(record);
        return record;
    }

    private void validateRating(int rating) {
        if (rating != 1 && rating != -1) {
            throw new WakerException(ErrorCode.INVALID_ARGUMENT, "rating must be 1 or -1");
        }
    }

    private String validateRunId(String runId) {
        return fileStore.sanitizeSegment(runId, "runId");
    }

    public record FeedbackStats(String runId, int total, int positive, int negative) {}
}
