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
 * PostgreSQL / JDBC implementation of {@link ProactiveDigestRepository}.
 */
public class JdbcProactiveDigestRepository implements ProactiveDigestRepository {

    private static final RowMapper<ProactiveDigestRecord> ROW_MAPPER = JdbcProactiveDigestRepository::mapRow;

    private final JdbcTemplate jdbcTemplate;

    public JdbcProactiveDigestRepository(JdbcTemplate jdbcTemplate) {
        this.jdbcTemplate = Objects.requireNonNull(jdbcTemplate, "jdbcTemplate must not be null");
    }

    @Override
    public void create(ProactiveDigestRecord record) {
        Objects.requireNonNull(record, "record must not be null");
        Instant now = record.createdAt() != null ? record.createdAt() : Instant.now();
        Instant updated = record.updatedAt() != null ? record.updatedAt() : now;
        String employeeId = (record.employeeId() == null || record.employeeId().isBlank())
                ? "general-assistant"
                : record.employeeId();
        String urgency = (record.urgency() == null || record.urgency().isBlank()) ? "normal" : record.urgency();
        String deliveryChannel =
                (record.deliveryChannel() == null || record.deliveryChannel().isBlank())
                        ? "web"
                        : record.deliveryChannel();
        String deliveryStatus =
                (record.deliveryStatus() == null || record.deliveryStatus().isBlank())
                        ? "pending"
                        : record.deliveryStatus();
        jdbcTemplate.update(
                """
                INSERT INTO proactive_digests (
                    id, user_id, project_id, employee_id, event_id, session_id, title,
                    summary_markdown, urgency, delivery_channel, delivery_status,
                    delivered_at, created_at, updated_at
                ) VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)
                """,
                record.id(),
                record.userId(),
                record.projectId(),
                employeeId,
                record.eventId(),
                record.sessionId(),
                record.title() == null ? "" : record.title(),
                record.summaryMarkdown(),
                urgency,
                deliveryChannel,
                deliveryStatus,
                toTimestamp(record.deliveredAt()),
                Timestamp.from(now),
                Timestamp.from(updated));
    }

    @Override
    public Optional<ProactiveDigestRecord> findById(String id) {
        if (id == null) {
            return Optional.empty();
        }
        return jdbcTemplate.query("SELECT * FROM proactive_digests WHERE id = ?", ROW_MAPPER, id).stream()
                .findFirst();
    }

    @Override
    public Optional<ProactiveDigestRecord> findByIdAndUser(String id, String userId) {
        if (id == null || userId == null) {
            return Optional.empty();
        }
        return jdbcTemplate
                .query("SELECT * FROM proactive_digests WHERE id = ? AND user_id = ?", ROW_MAPPER, id, userId)
                .stream()
                .findFirst();
    }

    @Override
    public Optional<ProactiveDigestRecord> findBySessionId(String sessionId) {
        if (sessionId == null) {
            return Optional.empty();
        }
        return jdbcTemplate
                .query(
                        "SELECT * FROM proactive_digests WHERE session_id = ? ORDER BY created_at DESC LIMIT 1",
                        ROW_MAPPER,
                        sessionId)
                .stream()
                .findFirst();
    }

    @Override
    public List<ProactiveDigestRecord> listByUser(String userId, int limit, int offset) {
        int safeLimit = Math.max(1, Math.min(limit, 500));
        int safeOffset = Math.max(0, offset);
        return jdbcTemplate.query(
                """
                SELECT * FROM proactive_digests
                WHERE user_id = ?
                ORDER BY created_at DESC
                LIMIT ? OFFSET ?
                """,
                ROW_MAPPER,
                userId,
                safeLimit,
                safeOffset);
    }

    @Override
    public List<ProactiveDigestRecord> listByProject(String projectId, String userId, int limit, int offset) {
        int safeLimit = Math.max(1, Math.min(limit, 500));
        int safeOffset = Math.max(0, offset);
        return jdbcTemplate.query(
                """
                SELECT * FROM proactive_digests
                WHERE project_id = ? AND user_id = ?
                ORDER BY created_at DESC
                LIMIT ? OFFSET ?
                """,
                ROW_MAPPER,
                projectId,
                userId,
                safeLimit,
                safeOffset);
    }

    @Override
    public List<ProactiveDigestRecord> listByDeliveryStatus(String deliveryStatus, int limit) {
        int safeLimit = Math.max(1, Math.min(limit, 500));
        return jdbcTemplate.query(
                """
                SELECT * FROM proactive_digests
                WHERE delivery_status = ?
                ORDER BY created_at ASC
                LIMIT ?
                """,
                ROW_MAPPER,
                deliveryStatus,
                safeLimit);
    }

    @Override
    public int updateDeliveryStatus(String id, String deliveryStatus, Instant deliveredAt) {
        return jdbcTemplate.update(
                """
                UPDATE proactive_digests
                SET delivery_status = ?, delivered_at = ?, updated_at = ?
                WHERE id = ?
                """,
                deliveryStatus,
                toTimestamp(deliveredAt),
                Timestamp.from(Instant.now()),
                id);
    }

    @Override
    public int deleteByIdAndUser(String id, String userId) {
        return jdbcTemplate.update("DELETE FROM proactive_digests WHERE id = ? AND user_id = ?", id, userId);
    }

    private static ProactiveDigestRecord mapRow(ResultSet rs, int rowNum) throws SQLException {
        return new ProactiveDigestRecord(
                rs.getString("id"),
                rs.getString("user_id"),
                rs.getString("project_id"),
                rs.getString("employee_id"),
                rs.getString("event_id"),
                rs.getString("session_id"),
                rs.getString("title"),
                rs.getString("summary_markdown"),
                rs.getString("urgency"),
                rs.getString("delivery_channel"),
                rs.getString("delivery_status"),
                toInstant(rs.getTimestamp("delivered_at")),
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
