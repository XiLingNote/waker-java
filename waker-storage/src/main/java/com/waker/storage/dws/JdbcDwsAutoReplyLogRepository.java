package com.waker.storage.dws;

import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Timestamp;
import java.time.Instant;
import java.util.List;
import java.util.Objects;
import java.util.Optional;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.jdbc.core.JdbcTemplate;

/** PostgreSQL / JDBC implementation of {@link DwsAutoReplyLogRepository}. */
public class JdbcDwsAutoReplyLogRepository implements DwsAutoReplyLogRepository {

    private static final String SELECT_COLUMNS =
            """
            SELECT id, user_id, event_key, listen_kind, conversation_id, sender_open_id, sender_name,
                   incoming_text, reply_text, status, detail, created_at, updated_at
            FROM dws_auto_reply_logs
            """;

    private final JdbcTemplate jdbcTemplate;

    public JdbcDwsAutoReplyLogRepository(JdbcTemplate jdbcTemplate) {
        this.jdbcTemplate = Objects.requireNonNull(jdbcTemplate, "jdbcTemplate must not be null");
    }

    @Override
    public boolean createIfAbsent(DwsAutoReplyLogRecord r) {
        Objects.requireNonNull(r, "record must not be null");
        Instant created = r.createdAt() == null ? Instant.now() : r.createdAt();
        try {
            jdbcTemplate.update(
                    """
                    INSERT INTO dws_auto_reply_logs (
                        id, user_id, event_key, listen_kind, conversation_id, sender_open_id, sender_name,
                        incoming_text, reply_text, status, detail, created_at, updated_at
                    ) VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)
                    """,
                    r.id(),
                    r.userId(),
                    r.eventKey(),
                    r.listenKind(),
                    r.conversationId(),
                    r.senderOpenId(),
                    r.senderName(),
                    r.incomingText(),
                    r.replyText(),
                    r.status(),
                    r.detail(),
                    Timestamp.from(created),
                    Timestamp.from(r.updatedAt() == null ? created : r.updatedAt()));
            return true;
        } catch (DuplicateKeyException ex) {
            return false;
        }
    }

    @Override
    public Optional<DwsAutoReplyLogRecord> findByIdAndUser(String id, String userId) {
        if (id == null || userId == null) {
            return Optional.empty();
        }
        return jdbcTemplate
                .query(
                        SELECT_COLUMNS + " WHERE id = ? AND user_id = ?",
                        JdbcDwsAutoReplyLogRepository::mapRow,
                        id,
                        userId)
                .stream()
                .findFirst();
    }

    @Override
    public List<DwsAutoReplyLogRecord> listRecentByUser(String userId, int limit) {
        int safeLimit = Math.max(1, Math.min(limit, 200));
        return jdbcTemplate.query(
                SELECT_COLUMNS + " WHERE user_id = ? ORDER BY created_at DESC LIMIT " + safeLimit,
                JdbcDwsAutoReplyLogRepository::mapRow,
                userId);
    }

    @Override
    public int transition(
            String id,
            String userId,
            String expectedStatus,
            String nextStatus,
            String replyText,
            String detail,
            Instant now) {
        return jdbcTemplate.update(
                """
                UPDATE dws_auto_reply_logs
                SET status = ?, reply_text = COALESCE(?, reply_text), detail = COALESCE(?, detail), updated_at = ?
                WHERE id = ? AND user_id = ? AND status = ?
                """,
                nextStatus,
                replyText,
                detail,
                Timestamp.from(now == null ? Instant.now() : now),
                id,
                userId,
                expectedStatus);
    }

    private static DwsAutoReplyLogRecord mapRow(ResultSet rs, int rowNum) throws SQLException {
        return new DwsAutoReplyLogRecord(
                rs.getString("id"),
                rs.getString("user_id"),
                rs.getString("event_key"),
                rs.getString("listen_kind"),
                rs.getString("conversation_id"),
                rs.getString("sender_open_id"),
                rs.getString("sender_name"),
                rs.getString("incoming_text"),
                rs.getString("reply_text"),
                rs.getString("status"),
                rs.getString("detail"),
                rs.getTimestamp("created_at").toInstant(),
                rs.getTimestamp("updated_at").toInstant());
    }
}
