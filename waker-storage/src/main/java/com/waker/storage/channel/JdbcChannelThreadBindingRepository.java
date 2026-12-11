package com.waker.storage.channel;

import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Timestamp;
import java.time.Instant;
import java.util.List;
import java.util.Objects;
import java.util.Optional;
import java.util.UUID;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.RowMapper;

/**
 * PostgreSQL / JDBC repository for {@code channel_thread_bindings}.
 */
public class JdbcChannelThreadBindingRepository implements ChannelThreadBindingRepository {

    private static final RowMapper<ChannelThreadBindingRecord> ROW_MAPPER = JdbcChannelThreadBindingRepository::mapRow;

    private final JdbcTemplate jdbcTemplate;

    public JdbcChannelThreadBindingRepository(JdbcTemplate jdbcTemplate) {
        this.jdbcTemplate = Objects.requireNonNull(jdbcTemplate, "jdbcTemplate must not be null");
    }

    @Override
    public ChannelThreadBindingRecord upsert(
            String userId,
            String channelType,
            String externalChatId,
            String externalUserId,
            String threadId,
            String sessionId,
            String employeeId,
            String metadataJson) {
        Objects.requireNonNull(userId, "userId must not be null");
        Objects.requireNonNull(channelType, "channelType must not be null");
        Objects.requireNonNull(externalChatId, "externalChatId must not be null");
        Objects.requireNonNull(externalUserId, "externalUserId must not be null");
        Objects.requireNonNull(threadId, "threadId must not be null");

        String safeSessionId = (sessionId == null || sessionId.isBlank()) ? threadId : sessionId.trim();
        String safeEmployeeId = (employeeId == null || employeeId.isBlank()) ? "general-assistant" : employeeId.trim();
        String safeMeta = metadataJson == null ? "{}" : metadataJson;
        Instant now = Instant.now();

        int updated = updateExisting(
                userId,
                channelType,
                externalChatId,
                externalUserId,
                threadId,
                safeSessionId,
                safeEmployeeId,
                safeMeta,
                now);
        if (updated == 0) {
            String id = UUID.randomUUID().toString();
            try {
                jdbcTemplate.update(
                        """
                        INSERT INTO channel_thread_bindings (
                            id, user_id, channel_type, external_chat_id, external_user_id,
                            thread_id, session_id, employee_id, metadata_json, created_at, updated_at
                        ) VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)
                        """,
                        id,
                        userId,
                        channelType,
                        externalChatId,
                        externalUserId,
                        threadId,
                        safeSessionId,
                        safeEmployeeId,
                        safeMeta,
                        Timestamp.from(now),
                        Timestamp.from(now));
            } catch (DuplicateKeyException ex) {
                updateExisting(
                        userId,
                        channelType,
                        externalChatId,
                        externalUserId,
                        threadId,
                        safeSessionId,
                        safeEmployeeId,
                        safeMeta,
                        now);
            }
        }
        return findByChannelAndExternal(channelType, externalChatId, externalUserId)
                .orElseThrow();
    }

    private int updateExisting(
            String userId,
            String channelType,
            String externalChatId,
            String externalUserId,
            String threadId,
            String safeSessionId,
            String safeEmployeeId,
            String safeMeta,
            Instant now) {
        return jdbcTemplate.update(
                """
                UPDATE channel_thread_bindings
                SET user_id = ?, thread_id = ?, session_id = ?, employee_id = ?, metadata_json = ?, updated_at = ?
                WHERE channel_type = ? AND external_chat_id = ? AND external_user_id = ?
                """,
                userId,
                threadId,
                safeSessionId,
                safeEmployeeId,
                safeMeta,
                Timestamp.from(now),
                channelType,
                externalChatId,
                externalUserId);
    }

    @Override
    public Optional<ChannelThreadBindingRecord> findByChannelAndExternal(
            String channelType, String externalChatId, String externalUserId) {
        if (channelType == null || externalChatId == null || externalUserId == null) {
            return Optional.empty();
        }
        return jdbcTemplate
                .query(
                        """
                        SELECT * FROM channel_thread_bindings
                        WHERE channel_type = ? AND external_chat_id = ? AND external_user_id = ?
                        """,
                        ROW_MAPPER,
                        channelType,
                        externalChatId,
                        externalUserId)
                .stream()
                .findFirst();
    }

    @Override
    public Optional<ChannelThreadBindingRecord> findBySessionId(String sessionId) {
        if (sessionId == null || sessionId.isBlank()) {
            return Optional.empty();
        }
        return jdbcTemplate
                .query(
                        """
                        SELECT * FROM channel_thread_bindings
                        WHERE session_id = ?
                        ORDER BY updated_at DESC
                        """,
                        ROW_MAPPER,
                        sessionId)
                .stream()
                .findFirst();
    }

    @Override
    public List<ChannelThreadBindingRecord> listByChannelAndChat(String channelType, String externalChatId) {
        if (channelType == null || externalChatId == null) {
            return List.of();
        }
        return jdbcTemplate.query(
                """
                SELECT * FROM channel_thread_bindings
                WHERE channel_type = ? AND external_chat_id = ?
                ORDER BY updated_at DESC
                """,
                ROW_MAPPER,
                channelType,
                externalChatId);
    }

    @Override
    public Optional<ChannelThreadBindingRecord> findLatestByChannelAndChat(String channelType, String externalChatId) {
        if (channelType == null || externalChatId == null) {
            return Optional.empty();
        }
        return jdbcTemplate
                .query(
                        """
                        SELECT * FROM channel_thread_bindings
                        WHERE channel_type = ? AND external_chat_id = ?
                        ORDER BY updated_at DESC
                        LIMIT 1
                        """,
                        ROW_MAPPER,
                        channelType,
                        externalChatId)
                .stream()
                .findFirst();
    }

    @Override
    public Optional<ChannelThreadBindingRecord> findLatestByUserAndChannel(String userId, String channelType) {
        if (userId == null || channelType == null) {
            return Optional.empty();
        }
        return jdbcTemplate
                .query(
                        """
                        SELECT * FROM channel_thread_bindings
                        WHERE user_id = ? AND channel_type = ?
                        ORDER BY updated_at DESC
                        LIMIT 1
                        """,
                        ROW_MAPPER,
                        userId,
                        channelType)
                .stream()
                .findFirst();
    }

    @Override
    public List<ChannelThreadBindingRecord> listByUser(String userId) {
        if (userId == null) {
            return List.of();
        }
        return jdbcTemplate.query(
                """
                SELECT * FROM channel_thread_bindings
                WHERE user_id = ?
                ORDER BY updated_at DESC
                """,
                ROW_MAPPER,
                userId);
    }

    @Override
    public int deleteByChannelAndUser(String channelType, String externalUserId) {
        if (channelType == null || externalUserId == null) {
            return 0;
        }
        return jdbcTemplate.update(
                """
                DELETE FROM channel_thread_bindings
                WHERE channel_type = ? AND external_user_id = ?
                """,
                channelType,
                externalUserId);
    }

    private static ChannelThreadBindingRecord mapRow(ResultSet rs, int rowNum) throws SQLException {
        return new ChannelThreadBindingRecord(
                rs.getString("id"),
                rs.getString("user_id"),
                rs.getString("channel_type"),
                rs.getString("external_chat_id"),
                rs.getString("external_user_id"),
                rs.getString("thread_id"),
                rs.getString("session_id"),
                rs.getString("employee_id"),
                rs.getString("metadata_json"),
                toInstant(rs.getTimestamp("created_at")),
                toInstant(rs.getTimestamp("updated_at")));
    }

    private static Instant toInstant(Timestamp ts) {
        return ts == null ? null : ts.toInstant();
    }
}
