package com.waker.storage.signal;

import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Timestamp;
import java.time.Instant;
import java.util.List;
import java.util.Objects;
import java.util.Optional;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.RowMapper;

/**
 * PostgreSQL / JDBC implementation of {@link SignalSourceRepository}.
 */
public class JdbcSignalSourceRepository implements SignalSourceRepository {

    private static final RowMapper<SignalSourceRecord> ROW_MAPPER = JdbcSignalSourceRepository::mapRow;

    private final JdbcTemplate jdbcTemplate;

    public JdbcSignalSourceRepository(JdbcTemplate jdbcTemplate) {
        this.jdbcTemplate = Objects.requireNonNull(jdbcTemplate, "jdbcTemplate must not be null");
    }

    @Override
    public void create(SignalSourceRecord record) {
        Objects.requireNonNull(record, "record must not be null");
        Instant now = record.createdAt() != null ? record.createdAt() : Instant.now();
        Instant updated = record.updatedAt() != null ? record.updatedAt() : now;
        String employeeId = (record.employeeId() == null || record.employeeId().isBlank())
                ? "general-assistant"
                : record.employeeId();
        jdbcTemplate.update(
                """
                INSERT INTO signal_sources (
                    id, user_id, project_id, employee_id, name, source_type, endpoint_url,
                    config_json, cron_expr, enabled, last_polled_at, last_fingerprint,
                    created_at, updated_at
                ) VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)
                """,
                record.id(),
                record.userId(),
                record.projectId(),
                employeeId,
                record.name(),
                record.sourceType(),
                record.endpointUrl(),
                record.configJson() == null ? "{}" : record.configJson(),
                record.cronExpr(),
                record.enabled(),
                toTimestamp(record.lastPolledAt()),
                record.lastFingerprint(),
                Timestamp.from(now),
                Timestamp.from(updated));
    }

    @Override
    public Optional<SignalSourceRecord> findById(String id) {
        if (id == null) {
            return Optional.empty();
        }
        return jdbcTemplate.query("SELECT * FROM signal_sources WHERE id = ?", ROW_MAPPER, id).stream()
                .findFirst();
    }

    @Override
    public Optional<SignalSourceRecord> findByIdAndUser(String id, String userId) {
        if (id == null || userId == null) {
            return Optional.empty();
        }
        return jdbcTemplate
                .query("SELECT * FROM signal_sources WHERE id = ? AND user_id = ?", ROW_MAPPER, id, userId)
                .stream()
                .findFirst();
    }

    @Override
    public List<SignalSourceRecord> listByProject(String projectId, String userId) {
        return jdbcTemplate.query(
                """
                SELECT * FROM signal_sources
                WHERE project_id = ? AND user_id = ?
                ORDER BY created_at DESC
                """,
                ROW_MAPPER,
                projectId,
                userId);
    }

    @Override
    public List<SignalSourceRecord> listEnabled() {
        return jdbcTemplate.query(
                "SELECT * FROM signal_sources WHERE enabled = TRUE ORDER BY created_at ASC", ROW_MAPPER);
    }

    @Override
    public int update(
            String id,
            String userId,
            String name,
            String endpointUrl,
            String configJson,
            String cronExpr,
            String employeeId,
            boolean enabled) {
        String safeEmployee = (employeeId == null || employeeId.isBlank()) ? "general-assistant" : employeeId;
        return jdbcTemplate.update(
                """
                UPDATE signal_sources
                SET name = ?, endpoint_url = ?, config_json = ?, cron_expr = ?,
                    employee_id = ?, enabled = ?, updated_at = ?
                WHERE id = ? AND user_id = ?
                """,
                name,
                endpointUrl,
                configJson == null ? "{}" : configJson,
                cronExpr,
                safeEmployee,
                enabled,
                Timestamp.from(Instant.now()),
                id,
                userId);
    }

    @Override
    public int updatePollState(String id, Instant lastPolledAt, String lastFingerprint) {
        Instant now = Instant.now();
        Instant polled = lastPolledAt == null ? now : lastPolledAt;
        return jdbcTemplate.update(
                """
                UPDATE signal_sources
                SET last_polled_at = ?, last_fingerprint = ?, updated_at = ?
                WHERE id = ?
                """,
                Timestamp.from(polled),
                lastFingerprint,
                Timestamp.from(now),
                id);
    }

    @Override
    public int deleteByIdAndUser(String id, String userId) {
        return jdbcTemplate.update("DELETE FROM signal_sources WHERE id = ? AND user_id = ?", id, userId);
    }

    private static SignalSourceRecord mapRow(ResultSet rs, int rowNum) throws SQLException {
        return new SignalSourceRecord(
                rs.getString("id"),
                rs.getString("user_id"),
                rs.getString("project_id"),
                rs.getString("employee_id"),
                rs.getString("name"),
                rs.getString("source_type"),
                rs.getString("endpoint_url"),
                rs.getString("config_json"),
                rs.getString("cron_expr"),
                rs.getBoolean("enabled"),
                toInstant(rs.getTimestamp("last_polled_at")),
                rs.getString("last_fingerprint"),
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
