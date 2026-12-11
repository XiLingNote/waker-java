package com.waker.storage.feedback;

import com.waker.common.error.ErrorCode;
import com.waker.common.error.WakerException;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Timestamp;
import java.time.Instant;
import java.util.List;
import java.util.Objects;
import java.util.Optional;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.RowMapper;

/**
 * PostgreSQL / JDBC implementation of {@link RunFeedbackRepository}.
 */
public class JdbcRunFeedbackRepository implements RunFeedbackRepository {

    private static final RowMapper<RunFeedbackRecord> ROW_MAPPER = JdbcRunFeedbackRepository::mapRow;

    private final JdbcTemplate jdbcTemplate;

    public JdbcRunFeedbackRepository(JdbcTemplate jdbcTemplate) {
        this.jdbcTemplate = Objects.requireNonNull(jdbcTemplate, "jdbcTemplate must not be null");
    }

    @Override
    public void create(RunFeedbackRecord feedback) {
        Objects.requireNonNull(feedback, "feedback must not be null");
        Instant now = feedback.createdAt() != null ? feedback.createdAt() : Instant.now();
        Instant updated = feedback.updatedAt() != null ? feedback.updatedAt() : now;
        try {
            jdbcTemplate.update(
                    """
                    INSERT INTO run_feedback (
                        id, run_id, thread_id, user_id, message_id, rating, comment, created_at, updated_at
                    ) VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?)
                    """,
                    feedback.id(),
                    feedback.runId(),
                    feedback.threadId(),
                    feedback.userId(),
                    feedback.messageId(),
                    feedback.rating(),
                    feedback.comment(),
                    Timestamp.from(now),
                    Timestamp.from(updated));
        } catch (DuplicateKeyException ex) {
            throw new WakerException(ErrorCode.CONFLICT, "Feedback already exists: " + feedback.id(), ex);
        }
    }

    @Override
    public Optional<RunFeedbackRecord> findByThreadRunAndUser(String threadId, String runId, String userId) {
        if (threadId == null || runId == null || userId == null) {
            return Optional.empty();
        }
        return jdbcTemplate
                .query(
                        """
                        SELECT * FROM run_feedback
                        WHERE thread_id = ? AND run_id = ? AND user_id = ?
                        ORDER BY created_at DESC
                        LIMIT 1
                        """,
                        ROW_MAPPER,
                        threadId,
                        runId,
                        userId)
                .stream()
                .findFirst();
    }

    @Override
    public int updateRatingAndComment(String id, int rating, String comment) {
        if (id == null) {
            return 0;
        }
        return jdbcTemplate.update(
                "UPDATE run_feedback SET rating = ?, comment = ?, updated_at = ? WHERE id = ?",
                rating,
                comment,
                Timestamp.from(Instant.now()),
                id);
    }

    @Override
    public List<RunFeedbackRecord> listByThreadAndRun(String threadId, String runId) {
        if (threadId == null || runId == null) {
            return List.of();
        }
        return jdbcTemplate.query(
                """
                SELECT * FROM run_feedback
                WHERE thread_id = ? AND run_id = ?
                ORDER BY created_at DESC
                """,
                ROW_MAPPER,
                threadId,
                runId);
    }

    @Override
    public int deleteByThreadRunAndUser(String threadId, String runId, String userId) {
        if (threadId == null || runId == null || userId == null) {
            return 0;
        }
        return jdbcTemplate.update(
                "DELETE FROM run_feedback WHERE thread_id = ? AND run_id = ? AND user_id = ?", threadId, runId, userId);
    }

    @Override
    public int deleteByIdAndUser(String id, String threadId, String runId, String userId) {
        if (id == null || threadId == null || runId == null || userId == null) {
            return 0;
        }
        return jdbcTemplate.update(
                "DELETE FROM run_feedback WHERE id = ? AND thread_id = ? AND run_id = ? AND user_id = ?",
                id,
                threadId,
                runId,
                userId);
    }

    private static RunFeedbackRecord mapRow(ResultSet rs, int rowNum) throws SQLException {
        return new RunFeedbackRecord(
                rs.getString("id"),
                rs.getString("run_id"),
                rs.getString("thread_id"),
                rs.getString("user_id"),
                rs.getString("message_id"),
                rs.getInt("rating"),
                rs.getString("comment"),
                toInstant(rs.getTimestamp("created_at")),
                toInstant(rs.getTimestamp("updated_at")));
    }

    private static Instant toInstant(Timestamp ts) {
        return ts == null ? null : ts.toInstant();
    }
}
