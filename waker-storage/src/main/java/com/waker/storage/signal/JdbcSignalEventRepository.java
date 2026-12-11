package com.waker.storage.signal;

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
 * PostgreSQL / JDBC implementation of {@link SignalEventRepository} with unique {@code (source_id, content_hash)}
 * deduplication.
 */
public class JdbcSignalEventRepository implements SignalEventRepository {

    private static final RowMapper<SignalEventRecord> ROW_MAPPER = JdbcSignalEventRepository::mapRow;

    private final JdbcTemplate jdbcTemplate;

    public JdbcSignalEventRepository(JdbcTemplate jdbcTemplate) {
        this.jdbcTemplate = Objects.requireNonNull(jdbcTemplate, "jdbcTemplate must not be null");
    }

    @Override
    public boolean insertIfAbsent(SignalEventRecord record) {
        Objects.requireNonNull(record, "record must not be null");
        Objects.requireNonNull(record.id(), "record.id must not be null");
        Objects.requireNonNull(record.sourceId(), "record.sourceId must not be null");
        Objects.requireNonNull(record.contentHash(), "record.contentHash must not be null");
        Instant now = record.createdAt() != null ? record.createdAt() : Instant.now();
        try {
            jdbcTemplate.update(
                    """
                    INSERT INTO signal_events (
                        id, source_id, content_hash, title, url, payload_json,
                        relevance_score, gate_decision, gate_reason, session_id,
                        employee_id, processed_at, created_at
                    ) VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)
                    """,
                    record.id(),
                    record.sourceId(),
                    record.contentHash(),
                    record.title() == null ? "" : record.title(),
                    record.url(),
                    record.payloadJson() == null ? "{}" : record.payloadJson(),
                    record.relevanceScore(),
                    (record.gateDecision() == null || record.gateDecision().isBlank())
                            ? "pending"
                            : record.gateDecision(),
                    record.gateReason() == null ? "" : record.gateReason(),
                    record.sessionId(),
                    record.employeeId(),
                    toTimestamp(record.processedAt()),
                    Timestamp.from(now));
            return true;
        } catch (DuplicateKeyException ex) {
            return false;
        }
    }

    @Override
    public boolean existsBySourceAndHash(String sourceId, String contentHash) {
        if (sourceId == null || contentHash == null) {
            return false;
        }
        Integer count = jdbcTemplate.queryForObject(
                "SELECT COUNT(*) FROM signal_events WHERE source_id = ? AND content_hash = ?",
                Integer.class,
                sourceId,
                contentHash);
        return count != null && count > 0;
    }

    @Override
    public Optional<SignalEventRecord> findById(String id) {
        if (id == null) {
            return Optional.empty();
        }
        return jdbcTemplate.query("SELECT * FROM signal_events WHERE id = ?", ROW_MAPPER, id).stream()
                .findFirst();
    }

    @Override
    public Optional<SignalEventRecord> findBySourceAndHash(String sourceId, String contentHash) {
        if (sourceId == null || contentHash == null) {
            return Optional.empty();
        }
        return jdbcTemplate
                .query(
                        "SELECT * FROM signal_events WHERE source_id = ? AND content_hash = ?",
                        ROW_MAPPER,
                        sourceId,
                        contentHash)
                .stream()
                .findFirst();
    }

    @Override
    public List<SignalEventRecord> listBySource(String sourceId, int limit, int offset) {
        int safeLimit = Math.max(1, Math.min(limit, 500));
        int safeOffset = Math.max(0, offset);
        return jdbcTemplate.query(
                """
                SELECT * FROM signal_events
                WHERE source_id = ?
                ORDER BY created_at DESC
                LIMIT ? OFFSET ?
                """,
                ROW_MAPPER,
                sourceId,
                safeLimit,
                safeOffset);
    }

    @Override
    public List<SignalEventRecord> listByGateDecision(String gateDecision, int limit) {
        int safeLimit = Math.max(1, Math.min(limit, 500));
        return jdbcTemplate.query(
                """
                SELECT * FROM signal_events
                WHERE gate_decision = ?
                ORDER BY created_at DESC
                LIMIT ?
                """,
                ROW_MAPPER,
                gateDecision,
                safeLimit);
    }

    @Override
    public int updateGateResult(
            String id,
            Double relevanceScore,
            String gateDecision,
            String gateReason,
            String sessionId,
            String employeeId,
            Instant processedAt) {
        Instant processed = processedAt == null ? Instant.now() : processedAt;
        return jdbcTemplate.update(
                """
                UPDATE signal_events
                SET relevance_score = ?, gate_decision = ?, gate_reason = ?,
                    session_id = ?, employee_id = ?, processed_at = ?
                WHERE id = ?
                """,
                relevanceScore,
                gateDecision,
                gateReason == null ? "" : gateReason,
                sessionId,
                employeeId,
                Timestamp.from(processed),
                id);
    }

    @Override
    public int deleteById(String id) {
        return jdbcTemplate.update("DELETE FROM signal_events WHERE id = ?", id);
    }

    private static SignalEventRecord mapRow(ResultSet rs, int rowNum) throws SQLException {
        double scoreVal = rs.getDouble("relevance_score");
        Double relevanceScore = rs.wasNull() ? null : scoreVal;
        return new SignalEventRecord(
                rs.getString("id"),
                rs.getString("source_id"),
                rs.getString("content_hash"),
                rs.getString("title"),
                rs.getString("url"),
                rs.getString("payload_json"),
                relevanceScore,
                rs.getString("gate_decision"),
                rs.getString("gate_reason"),
                rs.getString("session_id"),
                rs.getString("employee_id"),
                toInstant(rs.getTimestamp("processed_at")),
                toInstant(rs.getTimestamp("created_at")));
    }

    private static Timestamp toTimestamp(Instant instant) {
        return instant == null ? null : Timestamp.from(instant);
    }

    private static Instant toInstant(Timestamp ts) {
        return ts == null ? null : ts.toInstant();
    }
}
