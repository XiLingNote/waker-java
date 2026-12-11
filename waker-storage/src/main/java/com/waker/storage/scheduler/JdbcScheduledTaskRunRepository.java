package com.waker.storage.scheduler;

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
 * PostgreSQL / JDBC implementation of {@link ScheduledTaskRunRepository}.
 */
public class JdbcScheduledTaskRunRepository implements ScheduledTaskRunRepository {

    private static final RowMapper<ScheduledTaskRunRecord> ROW_MAPPER = JdbcScheduledTaskRunRepository::mapRow;

    private final JdbcTemplate jdbcTemplate;

    public JdbcScheduledTaskRunRepository(JdbcTemplate jdbcTemplate) {
        this.jdbcTemplate = Objects.requireNonNull(jdbcTemplate, "jdbcTemplate must not be null");
    }

    @Override
    public void create(ScheduledTaskRunRecord run) {
        Objects.requireNonNull(run, "run must not be null");
        Objects.requireNonNull(run.id(), "run.id must not be null");
        Objects.requireNonNull(run.taskId(), "run.taskId must not be null");
        Instant now = run.createdAt() != null ? run.createdAt() : Instant.now();
        Instant started = run.startedAt() != null ? run.startedAt() : now;
        Instant updated = run.updatedAt() != null ? run.updatedAt() : now;
        try {
            jdbcTemplate.update(
                    """
                    INSERT INTO scheduled_task_runs (
                        id, task_id, user_id, thread_id, trigger_type, status,
                        output_summary, error_message, stop_triggered,
                        started_at, finished_at, created_at, updated_at
                    ) VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)
                    """,
                    run.id(),
                    run.taskId(),
                    run.userId(),
                    run.threadId(),
                    (run.triggerType() == null || run.triggerType().isBlank()) ? "cron" : run.triggerType(),
                    (run.status() == null || run.status().isBlank()) ? "running" : run.status(),
                    run.outputSummary() == null ? "" : run.outputSummary(),
                    run.errorMessage(),
                    run.stopTriggered(),
                    Timestamp.from(started),
                    toTimestamp(run.finishedAt()),
                    Timestamp.from(now),
                    Timestamp.from(updated));
        } catch (DuplicateKeyException ex) {
            throw new WakerException(ErrorCode.CONFLICT, "Scheduled task run already exists: " + run.id(), ex);
        }
    }

    @Override
    public Optional<ScheduledTaskRunRecord> findById(String id) {
        if (id == null) {
            return Optional.empty();
        }
        return jdbcTemplate.query("SELECT * FROM scheduled_task_runs WHERE id = ?", ROW_MAPPER, id).stream()
                .findFirst();
    }

    @Override
    public int markCompleted(String id, String outputSummary, boolean stopTriggered) {
        if (id == null) {
            return 0;
        }
        Instant now = Instant.now();
        return jdbcTemplate.update(
                """
                UPDATE scheduled_task_runs
                SET status = ?, output_summary = ?, stop_triggered = ?, finished_at = ?, updated_at = ?
                WHERE id = ?
                """,
                stopTriggered ? "stopped" : "completed",
                outputSummary == null ? "" : outputSummary,
                stopTriggered,
                Timestamp.from(now),
                Timestamp.from(now),
                id);
    }

    @Override
    public int markFailed(String id, String errorMessage) {
        if (id == null) {
            return 0;
        }
        Instant now = Instant.now();
        return jdbcTemplate.update(
                """
                UPDATE scheduled_task_runs
                SET status = 'failed', error_message = ?, finished_at = ?, updated_at = ?
                WHERE id = ?
                """,
                errorMessage,
                Timestamp.from(now),
                Timestamp.from(now),
                id);
    }

    @Override
    public List<ScheduledTaskRunRecord> listByTask(String taskId, int limit) {
        if (taskId == null) {
            return List.of();
        }
        int safeLimit = Math.max(1, Math.min(limit, 200));
        return jdbcTemplate.query(
                "SELECT * FROM scheduled_task_runs WHERE task_id = ? ORDER BY started_at DESC LIMIT ?",
                ROW_MAPPER,
                taskId,
                safeLimit);
    }

    private static ScheduledTaskRunRecord mapRow(ResultSet rs, int rowNum) throws SQLException {
        return new ScheduledTaskRunRecord(
                rs.getString("id"),
                rs.getString("task_id"),
                rs.getString("user_id"),
                rs.getString("thread_id"),
                rs.getString("trigger_type"),
                rs.getString("status"),
                rs.getString("output_summary"),
                rs.getString("error_message"),
                rs.getBoolean("stop_triggered"),
                toInstant(rs.getTimestamp("started_at")),
                toInstant(rs.getTimestamp("finished_at")),
                toInstant(rs.getTimestamp("created_at")),
                toInstant(rs.getTimestamp("updated_at")));
    }

    private static Timestamp toTimestamp(Instant instant) {
        return instant == null ? null : Timestamp.from(instant);
    }

    private static Instant toInstant(Timestamp ts) {
        return ts == null ? null : ts.toInstant();
    }
}
