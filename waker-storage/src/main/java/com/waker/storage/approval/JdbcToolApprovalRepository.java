package com.waker.storage.approval;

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
 * PostgreSQL / JDBC implementation of {@link ToolApprovalRepository} with CAS status transitions.
 */
public class JdbcToolApprovalRepository implements ToolApprovalRepository {

    private static final RowMapper<ToolApprovalRecord> ROW_MAPPER = JdbcToolApprovalRepository::mapRow;

    private final JdbcTemplate jdbcTemplate;

    public JdbcToolApprovalRepository(JdbcTemplate jdbcTemplate) {
        this.jdbcTemplate = Objects.requireNonNull(jdbcTemplate, "jdbcTemplate must not be null");
    }

    @Override
    public void create(ToolApprovalRecord record) {
        Objects.requireNonNull(record, "record must not be null");
        Instant now = record.createdAt() != null ? record.createdAt() : Instant.now();
        Instant updated = record.updatedAt() != null ? record.updatedAt() : now;
        Instant expiresAt = record.expiresAt() != null ? record.expiresAt() : now.plusSeconds(3600);
        jdbcTemplate.update(
                """
                INSERT INTO tool_approval_requests (
                    id, session_id, run_id, employee_id, user_id, tool_call_id, tool_name,
                    tool_args_json, risk_level, status, decided_by, decision_note,
                    expires_at, decided_at, created_at, updated_at
                ) VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)
                """,
                record.id(),
                record.sessionId(),
                record.runId(),
                record.employeeId(),
                record.userId(),
                record.toolCallId(),
                record.toolName(),
                record.toolArgsJson() == null ? "{}" : record.toolArgsJson(),
                (record.riskLevel() == null || record.riskLevel().isBlank()) ? "high" : record.riskLevel(),
                (record.status() == null || record.status().isBlank()) ? "pending" : record.status(),
                record.decidedBy(),
                record.decisionNote() == null ? "" : record.decisionNote(),
                Timestamp.from(expiresAt),
                toTimestamp(record.decidedAt()),
                Timestamp.from(now),
                Timestamp.from(updated));
    }

    @Override
    public Optional<ToolApprovalRecord> findById(String id) {
        if (id == null) {
            return Optional.empty();
        }
        return jdbcTemplate.query("SELECT * FROM tool_approval_requests WHERE id = ?", ROW_MAPPER, id).stream()
                .findFirst();
    }

    @Override
    public List<ToolApprovalRecord> listBySession(String sessionId) {
        return jdbcTemplate.query(
                "SELECT * FROM tool_approval_requests WHERE session_id = ? ORDER BY created_at DESC",
                ROW_MAPPER,
                sessionId);
    }

    @Override
    public List<ToolApprovalRecord> listPendingByUser(String userId) {
        return jdbcTemplate.query(
                """
                SELECT * FROM tool_approval_requests
                WHERE user_id = ? AND status = 'pending'
                ORDER BY created_at DESC
                """,
                ROW_MAPPER,
                userId);
    }

    @Override
    public List<ToolApprovalRecord> listExpiredPending(Instant now) {
        Instant cutoff = now == null ? Instant.now() : now;
        return jdbcTemplate.query(
                """
                SELECT * FROM tool_approval_requests
                WHERE status = 'pending' AND expires_at < ?
                ORDER BY expires_at ASC
                """,
                ROW_MAPPER,
                Timestamp.from(cutoff));
    }

    @Override
    public int decide(
            String id,
            String expectedStatus,
            String newStatus,
            String decidedBy,
            String decisionNote,
            Instant decidedAt) {
        Instant now = decidedAt == null ? Instant.now() : decidedAt;
        return jdbcTemplate.update(
                """
                UPDATE tool_approval_requests
                SET status = ?, decided_by = ?, decision_note = ?, decided_at = ?, updated_at = ?
                WHERE id = ? AND status = ?
                """,
                newStatus,
                decidedBy,
                decisionNote == null ? "" : decisionNote,
                Timestamp.from(now),
                Timestamp.from(now),
                id,
                expectedStatus);
    }

    @Override
    public int revokeApprovedBySession(
            String sessionId, String userId, String revokedBy, String reason, Instant revokedAt) {
        if (sessionId == null || sessionId.isBlank()) {
            return 0;
        }
        Instant now = revokedAt == null ? Instant.now() : revokedAt;
        String safeReason = reason == null ? "" : reason;
        if (userId != null && !userId.isBlank()) {
            return jdbcTemplate.update(
                    """
                    UPDATE tool_approval_requests
                    SET status = 'revoked', decided_by = ?, decision_note = ?, updated_at = ?
                    WHERE session_id = ? AND user_id = ? AND status = 'approved'
                    """,
                    revokedBy,
                    safeReason,
                    Timestamp.from(now),
                    sessionId,
                    userId);
        }
        return jdbcTemplate.update(
                """
                UPDATE tool_approval_requests
                SET status = 'revoked', decided_by = ?, decision_note = ?, updated_at = ?
                WHERE session_id = ? AND status = 'approved'
                """,
                revokedBy,
                safeReason,
                Timestamp.from(now),
                sessionId);
    }

    @Override
    public int markExpired(Instant now) {
        Instant cutoff = now == null ? Instant.now() : now;
        return jdbcTemplate.update(
                """
                UPDATE tool_approval_requests
                SET status = 'expired', updated_at = ?
                WHERE status = 'pending' AND expires_at < ?
                """,
                Timestamp.from(cutoff),
                Timestamp.from(cutoff));
    }

    private static ToolApprovalRecord mapRow(ResultSet rs, int rowNum) throws SQLException {
        return new ToolApprovalRecord(
                rs.getString("id"),
                rs.getString("session_id"),
                rs.getString("run_id"),
                rs.getString("employee_id"),
                rs.getString("user_id"),
                rs.getString("tool_call_id"),
                rs.getString("tool_name"),
                rs.getString("tool_args_json"),
                rs.getString("risk_level"),
                rs.getString("status"),
                rs.getString("decided_by"),
                rs.getString("decision_note"),
                toInstant(rs.getTimestamp("expires_at")),
                toInstant(rs.getTimestamp("decided_at")),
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
