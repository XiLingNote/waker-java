package com.waker.storage.dws;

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

/** PostgreSQL / JDBC implementation of {@link DwsAutoReplySettingsRepository}. */
public class JdbcDwsAutoReplySettingsRepository implements DwsAutoReplySettingsRepository {

    private static final TypeReference<List<String>> LIST_TYPE = new TypeReference<>() {};
    private static final String SELECT_COLUMNS =
            """
            SELECT user_id, enabled, mode, scope, employee_id, custom_instructions, excluded_senders_json,
                   max_replies_per_hour, conversation_cooldown_seconds, watch_chat_ids, forward_to_user,
                   version, created_at, updated_at
            FROM dws_auto_reply_settings
            """;

    private final JdbcTemplate jdbcTemplate;

    public JdbcDwsAutoReplySettingsRepository(JdbcTemplate jdbcTemplate) {
        this.jdbcTemplate = Objects.requireNonNull(jdbcTemplate, "jdbcTemplate must not be null");
    }

    @Override
    public Optional<DwsAutoReplySettingsRecord> findByUser(String userId) {
        if (userId == null) {
            return Optional.empty();
        }
        return jdbcTemplate
                .query(SELECT_COLUMNS + " WHERE user_id = ?", JdbcDwsAutoReplySettingsRepository::mapRow, userId)
                .stream()
                .findFirst();
    }

    @Override
    public DwsAutoReplySettingsRecord save(DwsAutoReplySettingsRecord s) {
        Objects.requireNonNull(s, "settings must not be null");
        Timestamp now = Timestamp.from(Instant.now());
        String excludedJson = JsonUtils.toJson(s.excludedSenders());
        int updated = jdbcTemplate.update(
                """
                UPDATE dws_auto_reply_settings
                SET enabled = ?, mode = ?, scope = ?, employee_id = ?, custom_instructions = ?,
                    excluded_senders_json = ?, max_replies_per_hour = ?, conversation_cooldown_seconds = ?,
                    watch_chat_ids = ?, forward_to_user = ?,
                    version = version + 1, updated_at = ?
                WHERE user_id = ?
                """,
                s.enabled(),
                s.mode(),
                s.scope(),
                s.employeeId(),
                s.customInstructions(),
                excludedJson,
                s.maxRepliesPerHour(),
                s.conversationCooldownSeconds(),
                s.watchChatIds(),
                s.forwardToUser(),
                now,
                s.userId());
        if (updated == 0) {
            try {
                jdbcTemplate.update(
                        """
                        INSERT INTO dws_auto_reply_settings (
                            user_id, enabled, mode, scope, employee_id, custom_instructions, excluded_senders_json,
                            max_replies_per_hour, conversation_cooldown_seconds, watch_chat_ids, forward_to_user,
                            version, created_at, updated_at
                        ) VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, 1, ?, ?)
                        """,
                        s.userId(),
                        s.enabled(),
                        s.mode(),
                        s.scope(),
                        s.employeeId(),
                        s.customInstructions(),
                        excludedJson,
                        s.maxRepliesPerHour(),
                        s.conversationCooldownSeconds(),
                        s.watchChatIds(),
                        s.forwardToUser(),
                        now,
                        now);
            } catch (DuplicateKeyException race) {
                return save(s);
            }
        }
        return findByUser(s.userId()).orElseThrow();
    }

    @Override
    public List<DwsAutoReplySettingsRecord> listEnabled() {
        return jdbcTemplate.query(
                SELECT_COLUMNS + " WHERE enabled = TRUE ORDER BY user_id", JdbcDwsAutoReplySettingsRepository::mapRow);
    }

    private static DwsAutoReplySettingsRecord mapRow(ResultSet rs, int rowNum) throws SQLException {
        List<String> excluded;
        try {
            excluded = JsonUtils.fromJson(rs.getString("excluded_senders_json"), LIST_TYPE);
        } catch (Exception ex) {
            excluded = List.of();
        }
        return new DwsAutoReplySettingsRecord(
                rs.getString("user_id"),
                rs.getBoolean("enabled"),
                rs.getString("mode"),
                rs.getString("scope"),
                rs.getString("employee_id"),
                rs.getString("custom_instructions"),
                excluded,
                rs.getInt("max_replies_per_hour"),
                rs.getInt("conversation_cooldown_seconds"),
                rs.getString("watch_chat_ids"),
                rs.getString("forward_to_user"),
                rs.getLong("version"),
                rs.getTimestamp("created_at").toInstant(),
                rs.getTimestamp("updated_at").toInstant());
    }
}
