package com.waker.storage.lark;

import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Timestamp;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Objects;
import java.util.Optional;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.jdbc.core.JdbcTemplate;

/** PostgreSQL / JDBC implementation of {@link LarkAutoReplyLogRepository}. */
public class JdbcLarkAutoReplyLogRepository implements LarkAutoReplyLogRepository {

    private static final String SELECT_COLUMNS =
            """
            SELECT id, user_id, event_key, chat_id, message_id, sender_open_id, sender_name,
                   incoming_text, reply_text, status, detail, created_at, updated_at
            FROM lark_auto_reply_logs
            """;

    private final JdbcTemplate jdbcTemplate;

    public JdbcLarkAutoReplyLogRepository(JdbcTemplate jdbcTemplate) {
        this.jdbcTemplate = Objects.requireNonNull(jdbcTemplate, "jdbcTemplate must not be null");
    }

    @Override
    public boolean createIfAbsent(LarkAutoReplyLogRecord r) {
        Objects.requireNonNull(r, "record must not be null");
        Instant created = r.createdAt() == null ? Instant.now() : r.createdAt();
        try {
            jdbcTemplate.update(
                    """
                    INSERT INTO lark_auto_reply_logs (
                        id, user_id, event_key, chat_id, message_id, sender_open_id, sender_name,
                        incoming_text, reply_text, status, detail, created_at, updated_at
                    ) VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)
                    """,
                    r.id(),
                    r.userId(),
                    r.eventKey(),
                    r.chatId(),
                    r.messageId(),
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
    public Optional<LarkAutoReplyLogRecord> findByIdAndUser(String id, String userId) {
        if (id == null || userId == null) {
            return Optional.empty();
        }
        return jdbcTemplate
                .query(
                        SELECT_COLUMNS + " WHERE id = ? AND user_id = ?",
                        JdbcLarkAutoReplyLogRepository::mapRow,
                        id,
                        userId)
                .stream()
                .findFirst();
    }

    @Override
    public List<LarkAutoReplyLogRecord> listRecentByUser(String userId, String status, String query, int limit) {
        if (userId == null) {
            return List.of();
        }
        int safeLimit = Math.max(1, Math.min(limit, 200));
        StringBuilder sql = new StringBuilder(SELECT_COLUMNS).append(" WHERE user_id = ?");
        List<Object> params = new ArrayList<>();
        params.add(userId);

        if (status != null && !status.isBlank() && !"all".equalsIgnoreCase(status.trim())) {
            sql.append(" AND status = ?");
            params.add(status.trim().toLowerCase(Locale.ROOT));
        }
        if (query != null && !query.isBlank()) {
            String pattern = "%" + query.trim().toLowerCase(Locale.ROOT) + "%";
            sql.append(
                    " AND (LOWER(incoming_text) LIKE ? OR LOWER(reply_text) LIKE ? OR LOWER(COALESCE(sender_name, '')) LIKE ? OR LOWER(COALESCE(sender_open_id, '')) LIKE ? OR LOWER(COALESCE(chat_id, '')) LIKE ? OR LOWER(detail) LIKE ?)");
            params.add(pattern);
            params.add(pattern);
            params.add(pattern);
            params.add(pattern);
            params.add(pattern);
            params.add(pattern);
        }
        sql.append(" ORDER BY created_at DESC LIMIT ").append(safeLimit);
        return jdbcTemplate.query(sql.toString(), JdbcLarkAutoReplyLogRepository::mapRow, params.toArray());
    }

    @Override
    public long countByUserAndStatus(String userId, String status) {
        if (userId == null || status == null || status.isBlank()) {
            return 0L;
        }
        Long count = jdbcTemplate.queryForObject(
                "SELECT COUNT(*) FROM lark_auto_reply_logs WHERE user_id = ? AND status = ?",
                Long.class,
                userId,
                status.trim().toLowerCase(Locale.ROOT));
        return count == null ? 0L : count;
    }

    @Override
    public long countSentSince(String userId, Instant since) {
        if (userId == null || since == null) {
            return 0L;
        }
        Long count = jdbcTemplate.queryForObject(
                "SELECT COUNT(*) FROM lark_auto_reply_logs WHERE user_id = ? AND status = ? AND updated_at >= ?",
                Long.class,
                userId,
                LarkAutoReplyLogRecord.STATUS_SENT,
                Timestamp.from(since));
        return count == null ? 0L : count;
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
                UPDATE lark_auto_reply_logs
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

    private static LarkAutoReplyLogRecord mapRow(ResultSet rs, int rowNum) throws SQLException {
        return new LarkAutoReplyLogRecord(
                rs.getString("id"),
                rs.getString("user_id"),
                rs.getString("event_key"),
                rs.getString("chat_id"),
                rs.getString("message_id"),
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
