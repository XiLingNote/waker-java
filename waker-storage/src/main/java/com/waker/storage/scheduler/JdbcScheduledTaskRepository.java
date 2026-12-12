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
 * PostgreSQL / JDBC implementation of {@link ScheduledTaskRepository}.
 */
public class JdbcScheduledTaskRepository implements ScheduledTaskRepository {

    private static final RowMapper<ScheduledTaskRecord> ROW_MAPPER = JdbcScheduledTaskRepository::mapRow;

    private final JdbcTemplate jdbcTemplate;

    public JdbcScheduledTaskRepository(JdbcTemplate jdbcTemplate) {
        this.jdbcTemplate = Objects.requireNonNull(jdbcTemplate, "jdbcTemplate must not be null");
    }

    @Override
    public void create(ScheduledTaskRecord task) {
        Objects.requireNonNull(task, "task must not be null");
        Objects.requireNonNull(task.id(), "task.id must not be null");
        Objects.requireNonNull(task.userId(), "task.userId must not be null");
        Instant now = task.createdAt() != null ? task.createdAt() : Instant.now();
        Instant updated = task.updatedAt() != null ? task.updatedAt() : now;
        try {
            jdbcTemplate.update(
                    """
                    INSERT INTO scheduled_tasks (
                        id, user_id, thread_id, name, schedule_type, cron_expression, run_at,
                        timezone, prompt, stop_condition, status, last_run_at, next_run_at,
                        notification_config_json, created_at, updated_at
                    ) VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)
                    """,
                    task.id(),
                    task.userId(),
                    task.threadId(),
                    task.name(),
                    (task.scheduleType() == null || task.scheduleType().isBlank()) ? "cron" : task.scheduleType(),
                    task.cronExpression() == null ? "" : task.cronExpression(),
                    toTimestamp(task.runAt()),
                    (task.timezone() == null || task.timezone().isBlank()) ? "UTC" : task.timezone(),
                    task.prompt(),
                    task.stopCondition(),
                    (task.status() == null || task.status().isBlank()) ? "active" : task.status(),
                    toTimestamp(task.lastRunAt()),
                    toTimestamp(task.nextRunAt()),
                    task.notificationConfigJson() == null ? "{}" : task.notificationConfigJson(),
                    Timestamp.from(now),
                    Timestamp.from(updated));
        } catch (DuplicateKeyException ex) {
            throw new WakerException(ErrorCode.CONFLICT, "Scheduled task already exists: " + task.id(), ex);
        }
    }

    @Override
    public Optional<ScheduledTaskRecord> findById(String id) {
        if (id == null) {
            return Optional.empty();
        }
        return jdbcTemplate.query("SELECT * FROM scheduled_tasks WHERE id = ?", ROW_MAPPER, id).stream()
                .findFirst();
    }

    @Override
    public Optional<ScheduledTaskRecord> findByIdAndUser(String id, String userId) {
        if (id == null || userId == null) {
            return Optional.empty();
        }
        return jdbcTemplate
                .query("SELECT * FROM scheduled_tasks WHERE id = ? AND user_id = ?", ROW_MAPPER, id, userId)
                .stream()
                .findFirst();
    }

    @Override
    public List<ScheduledTaskRecord> listByUser(String userId) {
        if (userId == null) {
            return List.of();
        }
        return jdbcTemplate.query(
                "SELECT * FROM scheduled_tasks WHERE user_id = ? ORDER BY created_at DESC", ROW_MAPPER, userId);
    }

    @Override
    public List<ScheduledTaskRecord> findDueTasks(Instant now, int limit) {
        int safeLimit = Math.max(1, Math.min(limit, 200));
        Instant refTime = now == null ? Instant.now() : now;
        return jdbcTemplate.query(
                """
                SELECT * FROM scheduled_tasks
                WHERE status = 'active' AND next_run_at IS NOT NULL AND next_run_at <= ?
                ORDER BY next_run_at ASC
                LIMIT ?
                """,
                ROW_MAPPER,
                Timestamp.from(refTime),
                safeLimit);
    }

    @Override
    public int updateStatus(String id, String userId, String status, Instant nextRunAt) {
        if (id == null || userId == null) {
            return 0;
        }
        Instant now = Instant.now();
        return jdbcTemplate.update(
                "UPDATE scheduled_tasks SET status = ?, next_run_at = ?, updated_at = ? WHERE id = ? AND user_id = ?",
                status,
                toTimestamp(nextRunAt),
                Timestamp.from(now),
                id,
                userId);
    }

    @Override
    public int updateTask(ScheduledTaskRecord task) {
        if (task == null || task.id() == null || task.userId() == null) {
            return 0;
        }
        Instant now = Instant.now();
        return jdbcTemplate.update(
                """
                UPDATE scheduled_tasks
                SET thread_id = ?, name = ?, schedule_type = ?, cron_expression = ?, run_at = ?,
                    timezone = ?, prompt = ?, stop_condition = ?, status = ?, next_run_at = ?,
                    notification_config_json = ?, updated_at = ?
                WHERE id = ? AND user_id = ?
                """,
                task.threadId(),
                task.name(),
                (task.scheduleType() == null || task.scheduleType().isBlank()) ? "cron" : task.scheduleType(),
                task.cronExpression() == null ? "" : task.cronExpression(),
                toTimestamp(task.runAt()),
                (task.timezone() == null || task.timezone().isBlank()) ? "UTC" : task.timezone(),
                task.prompt(),
                task.stopCondition(),
                (task.status() == null || task.status().isBlank()) ? "active" : task.status(),
                toTimestamp(task.nextRunAt()),
                task.notificationConfigJson() == null ? "{}" : task.notificationConfigJson(),
                Timestamp.from(now),
                task.id(),
                task.userId());
    }

    @Override
    public int updateScheduleAfterRun(String id, String status, Instant lastRunAt, Instant nextRunAt) {
        if (id == null) {
            return 0;
        }
        Instant now = Instant.now();
        return jdbcTemplate.update(
                """
                UPDATE scheduled_tasks
                SET status = ?, last_run_at = ?, next_run_at = ?, updated_at = ?
                WHERE id = ?
                """,
                status,
                toTimestamp(lastRunAt),
                toTimestamp(nextRunAt),
                Timestamp.from(now),
                id);
    }

    @Override
    public int updateScheduleAndConfigAfterRun(
            String id, String status, Instant lastRunAt, Instant nextRunAt, String notificationConfigJson) {
        if (id == null) {
            return 0;
        }
        Instant now = Instant.now();
        return jdbcTemplate.update(
                """
                UPDATE scheduled_tasks
                SET status = ?, last_run_at = ?, next_run_at = ?, notification_config_json = ?, updated_at = ?
                WHERE id = ?
                """,
                status,
                toTimestamp(lastRunAt),
                toTimestamp(nextRunAt),
                notificationConfigJson == null ? "{}" : notificationConfigJson,
                Timestamp.from(now),
                id);
    }

    @Override
    public int deleteById(String id, String userId) {
        if (id == null || userId == null) {
            return 0;
        }
        return jdbcTemplate.update("DELETE FROM scheduled_tasks WHERE id = ? AND user_id = ?", id, userId);
    }

    private static ScheduledTaskRecord mapRow(ResultSet rs, int rowNum) throws SQLException {
        return new ScheduledTaskRecord(
                rs.getString("id"),
                rs.getString("user_id"),
                rs.getString("thread_id"),
                rs.getString("name"),
                rs.getString("schedule_type"),
                rs.getString("cron_expression"),
                toInstant(rs.getTimestamp("run_at")),
                rs.getString("timezone"),
                rs.getString("prompt"),
                rs.getString("stop_condition"),
                rs.getString("status"),
                toInstant(rs.getTimestamp("last_run_at")),
                toInstant(rs.getTimestamp("next_run_at")),
                rs.getString("notification_config_json"),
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
