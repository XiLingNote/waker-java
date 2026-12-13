package com.waker.storage.lark;

import com.fasterxml.jackson.core.type.TypeReference;
import com.waker.common.json.JsonUtils;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Timestamp;
import java.time.Instant;
import java.util.List;
import java.util.Objects;
import java.util.Optional;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.jdbc.core.JdbcTemplate;

/** PostgreSQL / JDBC implementation of {@link LarkAutoReplySettingsRepository}. */
public class JdbcLarkAutoReplySettingsRepository implements LarkAutoReplySettingsRepository {

    private static final TypeReference<List<String>> LIST_TYPE = new TypeReference<>() {};
    private static final String SELECT_COLUMNS =
            """
            SELECT user_id, enabled, mode, employee_id, watch_chat_ids, poll_interval_seconds,
                   allowed_chat_ids, allowed_sender_ids, excluded_senders_json, custom_prompt,
                   reply_suffix, max_daily_replies, conversation_cooldown_seconds,
                   version, created_at, updated_at
            FROM lark_auto_reply_settings
            """;

    private final JdbcTemplate jdbcTemplate;

    public JdbcLarkAutoReplySettingsRepository(JdbcTemplate jdbcTemplate) {
        this.jdbcTemplate = Objects.requireNonNull(jdbcTemplate, "jdbcTemplate must not be null");
    }

    @Override
    public Optional<LarkAutoReplySettingsRecord> findByUser(String userId) {
        if (userId == null) {
            return Optional.empty();
        }
        return jdbcTemplate
                .query(SELECT_COLUMNS + " WHERE user_id = ?", JdbcLarkAutoReplySettingsRepository::mapRow, userId)
                .stream()
                .findFirst();
    }

    @Override
    public LarkAutoReplySettingsRecord save(LarkAutoReplySettingsRecord s) {
        Objects.requireNonNull(s, "settings must not be null");
        Timestamp now = Timestamp.from(Instant.now());
        String excludedJson = JsonUtils.toJson(s.excludedSenders());
        int updated = jdbcTemplate.update(
                """
                UPDATE lark_auto_reply_settings
                SET enabled = ?, mode = ?, employee_id = ?, watch_chat_ids = ?, poll_interval_seconds = ?,
                    allowed_chat_ids = ?, allowed_sender_ids = ?, excluded_senders_json = ?,
                    custom_prompt = ?, reply_suffix = ?, max_daily_replies = ?,
                    conversation_cooldown_seconds = ?, version = version + 1, updated_at = ?
                WHERE user_id = ?
                """,
                s.enabled(),
                s.mode(),
                s.employeeId(),
                s.watchChatIds(),
                s.pollIntervalSeconds(),
                s.allowedChatIds(),
                s.allowedSenderIds(),
                excludedJson,
                s.customPrompt(),
                s.replySuffix(),
                s.maxDailyReplies(),
                s.conversationCooldownSeconds(),
                now,
                s.userId());
        if (updated == 0) {
            try {
                jdbcTemplate.update(
                        """
                        INSERT INTO lark_auto_reply_settings (
                            user_id, enabled, mode, employee_id, watch_chat_ids, poll_interval_seconds,
                            allowed_chat_ids, allowed_sender_ids, excluded_senders_json,
                            custom_prompt, reply_suffix, max_daily_replies,
                            conversation_cooldown_seconds, version, created_at, updated_at
                        ) VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, 1, ?, ?)
                        """,
                        s.userId(),
                        s.enabled(),
                        s.mode(),
                        s.employeeId(),
                        s.watchChatIds(),
                        s.pollIntervalSeconds(),
                        s.allowedChatIds(),
                        s.allowedSenderIds(),
                        excludedJson,
                        s.customPrompt(),
                        s.replySuffix(),
                        s.maxDailyReplies(),
                        s.conversationCooldownSeconds(),
                        now,
                        now);
            } catch (DuplicateKeyException race) {
                return save(s);
            }
        }
        return findByUser(s.userId()).orElseThrow();
    }

    @Override
    public List<LarkAutoReplySettingsRecord> listEnabled() {
        return jdbcTemplate.query(
                SELECT_COLUMNS + " WHERE enabled = TRUE ORDER BY user_id", JdbcLarkAutoReplySettingsRepository::mapRow);
    }

    private static LarkAutoReplySettingsRecord mapRow(ResultSet rs, int rowNum) throws SQLException {
        List<String> excluded;
        try {
            excluded = JsonUtils.fromJson(rs.getString("excluded_senders_json"), LIST_TYPE);
        } catch (Exception ex) {
            excluded = List.of();
        }
        return new LarkAutoReplySettingsRecord(
                rs.getString("user_id"),
                rs.getBoolean("enabled"),
                rs.getString("mode"),
                rs.getString("employee_id"),
                rs.getString("watch_chat_ids"),
                rs.getInt("poll_interval_seconds"),
                rs.getString("allowed_chat_ids"),
                rs.getString("allowed_sender_ids"),
                excluded,
                rs.getString("custom_prompt"),
                rs.getString("reply_suffix"),
                rs.getInt("max_daily_replies"),
                rs.getInt("conversation_cooldown_seconds"),
                rs.getLong("version"),
                rs.getTimestamp("created_at").toInstant(),
                rs.getTimestamp("updated_at").toInstant());
    }
}
