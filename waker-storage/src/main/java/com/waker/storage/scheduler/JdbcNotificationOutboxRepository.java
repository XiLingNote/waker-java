package com.waker.storage.scheduler;

import com.waker.common.error.ErrorCode;
import com.waker.common.error.WakerException;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Timestamp;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Collection;
import java.util.List;
import java.util.Locale;
import java.util.Objects;
import java.util.Optional;
import java.util.stream.Collectors;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.RowMapper;

/**
 * PostgreSQL / JDBC implementation of {@link NotificationOutboxRepository} with atomic outbox
 * idempotency protection.
 */
public class JdbcNotificationOutboxRepository implements NotificationOutboxRepository {

    private static final RowMapper<NotificationOutboxRecord> ROW_MAPPER = JdbcNotificationOutboxRepository::mapRow;

    private final JdbcTemplate jdbcTemplate;

    public JdbcNotificationOutboxRepository(JdbcTemplate jdbcTemplate) {
        this.jdbcTemplate = Objects.requireNonNull(jdbcTemplate, "jdbcTemplate must not be null");
    }

    @Override
    public void enqueue(NotificationOutboxRecord record) {
        validateRecord(record);
        try {
            insertRow(record);
        } catch (DuplicateKeyException ex) {
            throw new WakerException(ErrorCode.CONFLICT, "Outbox record already exists: " + record.id(), ex);
        }
    }

    @Override
    public boolean enqueueIfAbsent(NotificationOutboxRecord record) {
        validateRecord(record);
        String payload = normalizePayload(record.payloadJson());
        if (record.taskId() != null
                && existsByTaskAndChannelAndPayload(record.taskId(), record.channelType(), payload)) {
            return false;
        }
        try {
            insertRow(record);
            return true;
        } catch (DuplicateKeyException ex) {
            return false;
        }
    }

    @Override
    public Optional<NotificationOutboxRecord> findById(String id) {
        if (id == null) {
            return Optional.empty();
        }
        return jdbcTemplate.query("SELECT * FROM notification_outbox WHERE id = ?", ROW_MAPPER, id).stream()
                .findFirst();
    }

    @Override
    public boolean existsByTaskAndChannelAndPayload(String taskId, String channelType, String payloadJson) {
        if (taskId == null || channelType == null) {
            return false;
        }
        Integer count = jdbcTemplate.queryForObject(
                """
                SELECT COUNT(*) FROM notification_outbox
                WHERE task_id = ? AND channel_type = ? AND payload_json = ?
                """,
                Integer.class,
                taskId,
                channelType,
                normalizePayload(payloadJson));
        return count != null && count > 0;
    }

    @Override
    public List<NotificationOutboxRecord> listPending(int limit) {
        int safeLimit = Math.max(1, Math.min(limit, 200));
        return jdbcTemplate.query(
                "SELECT * FROM notification_outbox WHERE status = 'pending' ORDER BY created_at ASC LIMIT ?",
                ROW_MAPPER,
                safeLimit);
    }

    @Override
    public List<NotificationOutboxRecord> listDispatchable(
            int limit, Collection<String> allowedChannels, int maxRetries, Instant retryFailedBefore) {
        int safeLimit = Math.max(1, Math.min(limit, 200));
        int effectiveMaxRetries = Math.max(0, maxRetries);
        Instant cutoff = retryFailedBefore != null ? retryFailedBefore : Instant.now();

        List<String> cleanChannels = allowedChannels == null
                ? List.of()
                : allowedChannels.stream()
                        .filter(c -> c != null && !c.isBlank())
                        .map(c -> c.trim().toLowerCase(Locale.ROOT))
                        .distinct()
                        .toList();
        if (allowedChannels != null && cleanChannels.isEmpty()) {
            return List.of();
        }

        StringBuilder sql = new StringBuilder(
                "SELECT * FROM notification_outbox WHERE (status = 'pending' OR (status = 'failed' AND retry_count < LEAST(max_retries, ?) AND updated_at <= ?))");
        List<Object> params = new ArrayList<>();
        params.add(effectiveMaxRetries);
        params.add(Timestamp.from(cutoff));

        if (allowedChannels != null) {
            String placeholders = cleanChannels.stream().map(c -> "?").collect(Collectors.joining(", "));
            sql.append(" AND LOWER(channel_type) IN (").append(placeholders).append(')');
            params.addAll(cleanChannels);
        }

        sql.append(" ORDER BY retry_count ASC, updated_at ASC, created_at ASC LIMIT ?");
        params.add(safeLimit);

        return jdbcTemplate.query(sql.toString(), ROW_MAPPER, params.toArray());
    }

    @Override
    public List<NotificationOutboxRecord> listByTask(String taskId) {
        if (taskId == null) {
            return List.of();
        }
        return jdbcTemplate.query(
                "SELECT * FROM notification_outbox WHERE task_id = ? ORDER BY created_at DESC", ROW_MAPPER, taskId);
    }

    @Override
    public List<NotificationOutboxRecord> listByUser(String userId, int limit) {
        return listByUser(userId, null, limit);
    }

    @Override
    public List<NotificationOutboxRecord> listByUser(String userId, String status, int limit) {
        if (userId == null) {
            return List.of();
        }
        int safeLimit = Math.max(1, Math.min(limit, 200));
        if (status == null || status.isBlank()) {
            return jdbcTemplate.query(
                    "SELECT * FROM notification_outbox WHERE user_id = ? ORDER BY created_at DESC LIMIT ?",
                    ROW_MAPPER,
                    userId,
                    safeLimit);
        }
        return jdbcTemplate.query(
                "SELECT * FROM notification_outbox WHERE user_id = ? AND LOWER(status) = ? ORDER BY created_at DESC LIMIT ?",
                ROW_MAPPER,
                userId,
                status.trim().toLowerCase(Locale.ROOT),
                safeLimit);
    }

    @Override
    public int markSent(String id) {
        return markSent(id, null, Instant.now());
    }

    @Override
    public int markSent(String id, String deliveryReceipt, Instant deliveredAt) {
        if (id == null) {
            return 0;
        }
        Instant now = Instant.now();
        Instant effectiveDeliveredAt = deliveredAt != null ? deliveredAt : now;
        return jdbcTemplate.update(
                """
                UPDATE notification_outbox
                SET status = 'sent',
                    delivery_receipt = ?,
                    delivered_at = ?,
                    last_error = NULL,
                    updated_at = ?
                WHERE id = ?
                """,
                truncateReceipt(deliveryReceipt),
                Timestamp.from(effectiveDeliveredAt),
                Timestamp.from(now),
                id);
    }

    @Override
    public int markFailed(String id, String errorMessage) {
        if (id == null) {
            return 0;
        }
        Instant now = Instant.now();
        return jdbcTemplate.update(
                """
                UPDATE notification_outbox
                SET status = CASE
                        WHEN (retry_count + 1) >= (CASE WHEN max_retries < 1 THEN 1 ELSE max_retries END)
                            THEN 'dead_letter'
                        ELSE 'failed'
                    END,
                    retry_count = retry_count + 1,
                    last_error = ?,
                    updated_at = ?
                WHERE id = ?
                """,
                errorMessage,
                Timestamp.from(now),
                id);
    }

    @Override
    public int markDeadLetter(String id, String errorMessage) {
        if (id == null) {
            return 0;
        }
        Instant now = Instant.now();
        return jdbcTemplate.update(
                """
                UPDATE notification_outbox
                SET status = 'dead_letter',
                    last_error = ?,
                    updated_at = ?
                WHERE id = ?
                """,
                errorMessage,
                Timestamp.from(now),
                id);
    }

    @Override
    public int resetForRetry(String id, String channelType, String payloadJson) {
        if (id == null) {
            return 0;
        }
        Instant now = Instant.now();
        String cleanChannel = (channelType == null || channelType.isBlank()) ? null : channelType.trim();
        String cleanPayload = (payloadJson == null || payloadJson.isBlank()) ? "{}" : payloadJson;
        return jdbcTemplate.update(
                """
                UPDATE notification_outbox
                SET channel_type = COALESCE(?, channel_type),
                    payload_json = ?,
                    status = 'pending',
                    retry_count = 0,
                    last_error = NULL,
                    delivery_receipt = NULL,
                    delivered_at = NULL,
                    updated_at = ?
                WHERE id = ?
                """,
                cleanChannel,
                cleanPayload,
                Timestamp.from(now),
                id);
    }

    private void insertRow(NotificationOutboxRecord record) {
        Instant now = record.createdAt() != null ? record.createdAt() : Instant.now();
        Instant updated = record.updatedAt() != null ? record.updatedAt() : now;
        jdbcTemplate.update(
                """
                INSERT INTO notification_outbox (
                    id, user_id, task_id, channel_type, payload_json, status, retry_count,
                    last_error, created_at, updated_at, max_retries, delivery_receipt, delivered_at
                ) VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)
                """,
                record.id(),
                record.userId(),
                record.taskId(),
                record.channelType(),
                normalizePayload(record.payloadJson()),
                (record.status() == null || record.status().isBlank()) ? "pending" : record.status(),
                Math.max(0, record.retryCount()),
                record.lastError(),
                Timestamp.from(now),
                Timestamp.from(updated),
                normalizeMaxRetries(record.maxRetries()),
                truncateReceipt(record.deliveryReceipt()),
                record.deliveredAt() == null ? null : Timestamp.from(record.deliveredAt()));
    }

    private static void validateRecord(NotificationOutboxRecord record) {
        Objects.requireNonNull(record, "record must not be null");
        Objects.requireNonNull(record.id(), "record.id must not be null");
        Objects.requireNonNull(record.userId(), "record.userId must not be null");
        Objects.requireNonNull(record.channelType(), "record.channelType must not be null");
    }

    private static String normalizePayload(String payloadJson) {
        return payloadJson == null ? "{}" : payloadJson;
    }

    private static int normalizeMaxRetries(int maxRetries) {
        return maxRetries <= 0 ? NotificationOutboxRecord.DEFAULT_MAX_RETRIES : maxRetries;
    }

    private static String truncateReceipt(String deliveryReceipt) {
        if (deliveryReceipt == null) {
            return null;
        }
        return deliveryReceipt.length() > 255 ? deliveryReceipt.substring(0, 255) : deliveryReceipt;
    }

    private static NotificationOutboxRecord mapRow(ResultSet rs, int rowNum) throws SQLException {
        return new NotificationOutboxRecord(
                rs.getString("id"),
                rs.getString("user_id"),
                rs.getString("task_id"),
                rs.getString("channel_type"),
                rs.getString("payload_json"),
                rs.getString("status"),
                rs.getInt("retry_count"),
                rs.getString("last_error"),
                toInstant(rs.getTimestamp("created_at")),
                toInstant(rs.getTimestamp("updated_at")),
                rs.getInt("max_retries"),
                rs.getString("delivery_receipt"),
                toInstant(rs.getTimestamp("delivered_at")));
    }

    private static Instant toInstant(Timestamp ts) {
        return ts == null ? null : ts.toInstant();
    }
}
