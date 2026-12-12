package com.waker.storage.run;

import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Timestamp;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Objects;
import java.util.Optional;
import java.util.stream.Collectors;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.RowMapper;

/**
 * PostgreSQL / H2 JDBC implementation of {@link RunRepository} backed by the V001 {@code runs} table.
 */
public class JdbcRunRepository implements RunRepository {

    private static final RowMapper<RunRecord> ROW_MAPPER = JdbcRunRepository::mapRow;
    private static final int MAX_PAGE_SIZE = 200;

    private final JdbcTemplate jdbcTemplate;

    public JdbcRunRepository(JdbcTemplate jdbcTemplate) {
        this.jdbcTemplate = Objects.requireNonNull(jdbcTemplate, "jdbcTemplate must not be null");
    }

    @Override
    public void upsert(RunRecord record) {
        Objects.requireNonNull(record, "record must not be null");
        Objects.requireNonNull(record.runId(), "record.runId must not be null");
        Objects.requireNonNull(record.threadId(), "record.threadId must not be null");
        Objects.requireNonNull(record.userId(), "record.userId must not be null");

        Instant now = Instant.now();
        Instant createdAt = record.createdAt() != null ? record.createdAt() : now;
        Instant updatedAt = record.updatedAt() != null ? record.updatedAt() : now;
        Instant startedAt = record.startedAt() != null ? record.startedAt() : createdAt;
        String status = (record.status() == null || record.status().isBlank())
                ? "completed"
                : record.status().trim();
        String inputJson = record.inputJson() == null || record.inputJson().isBlank() ? "{}" : record.inputJson();
        String outputJson = record.outputJson() == null || record.outputJson().isBlank() ? "{}" : record.outputJson();
        String tokenUsageJson =
                record.tokenUsageJson() == null || record.tokenUsageJson().isBlank() ? "{}" : record.tokenUsageJson();

        int updated = executeUpdate(
                record.runId(),
                status,
                record.modelName(),
                inputJson,
                outputJson,
                record.errorCode(),
                record.errorMessage(),
                tokenUsageJson,
                startedAt,
                record.finishedAt(),
                updatedAt);
        if (updated > 0) {
            return;
        }

        try {
            jdbcTemplate.update(
                    """
                    INSERT INTO runs (
                        run_id, thread_id, user_id, idempotency_key, status, model_name,
                        input_json, output_json, error_code, error_message, token_usage_json,
                        started_at, finished_at, created_at, updated_at
                    ) VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)
                    """,
                    record.runId(),
                    record.threadId(),
                    record.userId(),
                    record.idempotencyKey(),
                    status,
                    record.modelName(),
                    inputJson,
                    outputJson,
                    record.errorCode(),
                    record.errorMessage(),
                    tokenUsageJson,
                    toTimestamp(startedAt),
                    toTimestamp(record.finishedAt()),
                    toTimestamp(createdAt),
                    toTimestamp(updatedAt));
        } catch (DuplicateKeyException ignored) {
            executeUpdate(
                    record.runId(),
                    status,
                    record.modelName(),
                    inputJson,
                    outputJson,
                    record.errorCode(),
                    record.errorMessage(),
                    tokenUsageJson,
                    startedAt,
                    record.finishedAt(),
                    updatedAt);
        }
    }

    private int executeUpdate(
            String runId,
            String status,
            String modelName,
            String inputJson,
            String outputJson,
            String errorCode,
            String errorMessage,
            String tokenUsageJson,
            Instant startedAt,
            Instant finishedAt,
            Instant updatedAt) {
        return jdbcTemplate.update(
                """
                UPDATE runs
                SET status = ?,
                    model_name = COALESCE(?, model_name),
                    input_json = ?,
                    output_json = ?,
                    error_code = ?,
                    error_message = ?,
                    token_usage_json = ?,
                    started_at = COALESCE(?, started_at),
                    finished_at = COALESCE(?, finished_at),
                    updated_at = ?
                WHERE run_id = ?
                """,
                status,
                modelName,
                inputJson,
                outputJson,
                errorCode,
                errorMessage,
                tokenUsageJson,
                toTimestamp(startedAt),
                toTimestamp(finishedAt),
                toTimestamp(updatedAt),
                runId);
    }

    @Override
    public Optional<RunRecord> findById(String runId) {
        if (runId == null || runId.isBlank()) {
            return Optional.empty();
        }
        return jdbcTemplate.query("SELECT * FROM runs WHERE run_id = ?", ROW_MAPPER, runId.trim()).stream()
                .findFirst();
    }

    @Override
    public List<RunRecord> listByUserSince(String userId, Instant since) {
        if (userId == null || userId.isBlank()) {
            return List.of();
        }
        if (since == null) {
            return jdbcTemplate.query(
                    """
                    SELECT * FROM runs
                    WHERE user_id = ?
                    ORDER BY COALESCE(started_at, created_at) DESC, created_at DESC, run_id DESC
                    """,
                    ROW_MAPPER,
                    userId.trim());
        }
        return jdbcTemplate.query(
                """
                SELECT * FROM runs
                WHERE user_id = ?
                  AND COALESCE(started_at, created_at) >= ?
                ORDER BY COALESCE(started_at, created_at) DESC, created_at DESC, run_id DESC
                """,
                ROW_MAPPER,
                userId.trim(),
                Timestamp.from(since));
    }

    @Override
    public List<RunRecord> listByUserPaged(String userId, String statusFilter, int limit, int offset) {
        if (userId == null || userId.isBlank()) {
            return List.of();
        }
        int safeLimit = Math.max(1, Math.min(limit, MAX_PAGE_SIZE));
        int safeOffset = Math.max(0, offset);
        List<String> statuses = RunRepository.expandStatusFilter(statusFilter);

        StringBuilder sql = new StringBuilder("SELECT * FROM runs WHERE user_id = ?");
        List<Object> args = new ArrayList<>();
        args.add(userId.trim());
        if (!statuses.isEmpty()) {
            String placeholders = statuses.stream().map(ignored -> "?").collect(Collectors.joining(", "));
            sql.append(" AND LOWER(status) IN (").append(placeholders).append(")");
            args.addAll(statuses);
        }
        sql.append(" ORDER BY COALESCE(started_at, created_at) DESC, created_at DESC, run_id DESC LIMIT ? OFFSET ?");
        args.add(safeLimit);
        args.add(safeOffset);
        return jdbcTemplate.query(sql.toString(), ROW_MAPPER, args.toArray());
    }

    @Override
    public long countByUser(String userId, String statusFilter) {
        if (userId == null || userId.isBlank()) {
            return 0L;
        }
        List<String> statuses = RunRepository.expandStatusFilter(statusFilter);
        StringBuilder sql = new StringBuilder("SELECT COUNT(*) FROM runs WHERE user_id = ?");
        List<Object> args = new ArrayList<>();
        args.add(userId.trim());
        if (!statuses.isEmpty()) {
            String placeholders = statuses.stream().map(ignored -> "?").collect(Collectors.joining(", "));
            sql.append(" AND LOWER(status) IN (").append(placeholders).append(")");
            args.addAll(statuses);
        }
        Long count = jdbcTemplate.queryForObject(sql.toString(), Long.class, args.toArray());
        return count == null ? 0L : count;
    }

    @Override
    public List<RunRecord> listByThreadAndUser(String threadId, String userId) {
        if (threadId == null || threadId.isBlank() || userId == null || userId.isBlank()) {
            return List.of();
        }
        return jdbcTemplate.query(
                """
                SELECT * FROM runs
                WHERE thread_id = ? AND user_id = ?
                ORDER BY COALESCE(started_at, created_at) DESC, created_at DESC, run_id DESC
                """,
                ROW_MAPPER,
                threadId.trim(),
                userId.trim());
    }

    private static RunRecord mapRow(ResultSet rs, int rowNum) throws SQLException {
        return new RunRecord(
                rs.getString("run_id"),
                rs.getString("thread_id"),
                rs.getString("user_id"),
                rs.getString("idempotency_key"),
                rs.getString("status"),
                rs.getString("model_name"),
                rs.getString("input_json"),
                rs.getString("output_json"),
                rs.getString("error_code"),
                rs.getString("error_message"),
                rs.getString("token_usage_json"),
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
