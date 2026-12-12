package com.waker.storage.subagent;

import com.waker.common.error.ErrorCode;
import com.waker.common.error.WakerException;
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
 * PostgreSQL / H2-PostgreSQL JDBC implementation of {@link SubagentBatchRepository}.
 */
public class JdbcSubagentBatchRepository implements SubagentBatchRepository {

    private static final RowMapper<SubagentBatchRecord> BATCH_MAPPER = JdbcSubagentBatchRepository::mapBatch;
    private static final RowMapper<SubagentBatchItemRecord> ITEM_MAPPER = JdbcSubagentBatchRepository::mapItem;

    private final JdbcTemplate jdbcTemplate;

    public JdbcSubagentBatchRepository(JdbcTemplate jdbcTemplate) {
        this.jdbcTemplate = Objects.requireNonNull(jdbcTemplate, "jdbcTemplate must not be null");
    }

    @Override
    public void createBatch(SubagentBatchRecord batch) {
        Objects.requireNonNull(batch, "batch must not be null");
        Objects.requireNonNull(batch.id(), "batch.id must not be null");
        Objects.requireNonNull(batch.userId(), "batch.userId must not be null");
        Objects.requireNonNull(batch.threadId(), "batch.threadId must not be null");
        Instant now = batch.createdAt() != null ? batch.createdAt() : Instant.now();
        Instant updated = batch.updatedAt() != null ? batch.updatedAt() : now;
        try {
            jdbcTemplate.update(
                    """
                    INSERT INTO subagent_batches (
                        id, user_id, thread_id, run_id, status, summary_text,
                        artifacts_json, acceptance_json, created_at, updated_at
                    ) VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?)
                    """,
                    batch.id(),
                    batch.userId(),
                    batch.threadId(),
                    batch.runId() == null ? "" : batch.runId(),
                    (batch.status() == null || batch.status().isBlank()) ? "pending" : batch.status(),
                    batch.summaryText() == null ? "" : batch.summaryText(),
                    batch.artifactsJson() == null ? "{}" : batch.artifactsJson(),
                    batch.acceptanceJson() == null ? "{}" : batch.acceptanceJson(),
                    Timestamp.from(now),
                    Timestamp.from(updated));
        } catch (DuplicateKeyException ex) {
            throw new WakerException(ErrorCode.CONFLICT, "Subagent batch already exists: " + batch.id(), ex);
        }
    }

    @Override
    public void createItem(SubagentBatchItemRecord item) {
        Objects.requireNonNull(item, "item must not be null");
        Objects.requireNonNull(item.id(), "item.id must not be null");
        Objects.requireNonNull(item.batchId(), "item.batchId must not be null");
        Objects.requireNonNull(item.itemKey(), "item.itemKey must not be null");
        Instant now = item.createdAt() != null ? item.createdAt() : Instant.now();
        Instant updated = item.updatedAt() != null ? item.updatedAt() : now;
        try {
            jdbcTemplate.update(
                    """
                    INSERT INTO subagent_batch_items (
                        id, batch_id, item_key, role_name, model_name, prompt, depends_on_json,
                        status, lease_owner, lease_expires_at, result_summary, sources_json,
                        artifacts_json, error_message, started_at, finished_at, created_at, updated_at
                    ) VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)
                    """,
                    item.id(),
                    item.batchId(),
                    item.itemKey(),
                    (item.roleName() == null || item.roleName().isBlank()) ? "general_purpose" : item.roleName(),
                    item.modelName(),
                    item.prompt() == null ? "" : item.prompt(),
                    item.dependsOnJson() == null ? "[]" : item.dependsOnJson(),
                    (item.status() == null || item.status().isBlank()) ? "pending" : item.status(),
                    item.leaseOwner(),
                    toTimestamp(item.leaseExpiresAt()),
                    item.resultSummary() == null ? "" : item.resultSummary(),
                    item.sourcesJson() == null ? "[]" : item.sourcesJson(),
                    item.artifactsJson() == null ? "{}" : item.artifactsJson(),
                    item.errorMessage(),
                    toTimestamp(item.startedAt()),
                    toTimestamp(item.finishedAt()),
                    Timestamp.from(now),
                    Timestamp.from(updated));
        } catch (DuplicateKeyException ex) {
            throw new WakerException(
                    ErrorCode.CONFLICT,
                    "Duplicate subagent batch item key '" + item.itemKey() + "' in batch " + item.batchId(),
                    ex);
        }
    }

    @Override
    public Optional<SubagentBatchRecord> findBatch(String batchId) {
        if (batchId == null || batchId.isBlank()) {
            return Optional.empty();
        }
        return jdbcTemplate.query("SELECT * FROM subagent_batches WHERE id = ?", BATCH_MAPPER, batchId).stream()
                .findFirst();
    }

    @Override
    public Optional<SubagentBatchRecord> findBatchByIdAndUser(String batchId, String userId) {
        if (batchId == null || batchId.isBlank() || userId == null || userId.isBlank()) {
            return Optional.empty();
        }
        return jdbcTemplate
                .query(
                        "SELECT * FROM subagent_batches WHERE id = ? AND user_id = ?",
                        BATCH_MAPPER,
                        batchId,
                        userId)
                .stream()
                .findFirst();
    }

    @Override
    public List<SubagentBatchRecord> listBatchesByThread(String threadId, String userId, int limit, int offset) {
        if (threadId == null || threadId.isBlank() || userId == null || userId.isBlank()) {
            return List.of();
        }
        int safeLimit = Math.max(1, Math.min(limit, 200));
        int safeOffset = Math.max(0, offset);
        return jdbcTemplate.query(
                """
                SELECT * FROM subagent_batches
                WHERE thread_id = ? AND user_id = ?
                ORDER BY created_at DESC, id DESC
                LIMIT ? OFFSET ?
                """,
                BATCH_MAPPER,
                threadId,
                userId,
                safeLimit,
                safeOffset);
    }

    @Override
    public int updateBatchStatus(
            String batchId, String status, String summaryText, String artifactsJson, String acceptanceJson) {
        if (batchId == null || batchId.isBlank()) {
            return 0;
        }
        Instant now = Instant.now();
        return jdbcTemplate.update(
                """
                UPDATE subagent_batches
                SET status = ?, summary_text = ?, artifacts_json = ?, acceptance_json = ?, updated_at = ?
                WHERE id = ?
                """,
                status,
                summaryText == null ? "" : summaryText,
                artifactsJson == null ? "{}" : artifactsJson,
                acceptanceJson == null ? "{}" : acceptanceJson,
                Timestamp.from(now),
                batchId);
    }

    @Override
    public Optional<SubagentBatchItemRecord> findItem(String itemId) {
        if (itemId == null || itemId.isBlank()) {
            return Optional.empty();
        }
        return jdbcTemplate.query("SELECT * FROM subagent_batch_items WHERE id = ?", ITEM_MAPPER, itemId).stream()
                .findFirst();
    }

    @Override
    public List<SubagentBatchItemRecord> listItems(String batchId) {
        if (batchId == null || batchId.isBlank()) {
            return List.of();
        }
        return jdbcTemplate.query(
                "SELECT * FROM subagent_batch_items WHERE batch_id = ? ORDER BY created_at ASC, id ASC",
                ITEM_MAPPER,
                batchId);
    }

    @Override
    public int acquireLease(String itemId, String leaseOwner, Instant expiresAt) {
        if (itemId == null || itemId.isBlank()) {
            return 0;
        }
        Instant now = Instant.now();
        Instant safeExpires = expiresAt == null ? now.plusSeconds(300) : expiresAt;
        return jdbcTemplate.update(
                """
                UPDATE subagent_batch_items
                SET status = 'running', lease_owner = ?, lease_expires_at = ?,
                    started_at = ?, finished_at = NULL, error_message = NULL, updated_at = ?
                WHERE id = ? AND (status = 'pending' OR (status = 'running' AND lease_expires_at < ?))
                """,
                leaseOwner,
                Timestamp.from(safeExpires),
                Timestamp.from(now),
                Timestamp.from(now),
                itemId,
                Timestamp.from(now));
    }

    @Override
    public int markItemCompleted(String itemId, String resultSummary, String sourcesJson, String artifactsJson) {
        if (itemId == null || itemId.isBlank()) {
            return 0;
        }
        Instant now = Instant.now();
        return jdbcTemplate.update(
                """
                UPDATE subagent_batch_items
                SET status = 'completed', result_summary = ?, sources_json = ?, artifacts_json = ?,
                    error_message = NULL, lease_owner = NULL, lease_expires_at = NULL,
                    finished_at = ?, updated_at = ?
                WHERE id = ?
                """,
                resultSummary == null ? "" : resultSummary,
                sourcesJson == null ? "[]" : sourcesJson,
                artifactsJson == null ? "{}" : artifactsJson,
                Timestamp.from(now),
                Timestamp.from(now),
                itemId);
    }

    @Override
    public int markItemFailed(String itemId, String errorMessage) {
        if (itemId == null || itemId.isBlank()) {
            return 0;
        }
        Instant now = Instant.now();
        return jdbcTemplate.update(
                """
                UPDATE subagent_batch_items
                SET status = 'failed', error_message = ?, lease_owner = NULL, lease_expires_at = NULL,
                    finished_at = ?, updated_at = ?
                WHERE id = ?
                """,
                errorMessage,
                Timestamp.from(now),
                Timestamp.from(now),
                itemId);
    }

    @Override
    public int markItemCancelled(String itemId, String reason) {
        if (itemId == null || itemId.isBlank()) {
            return 0;
        }
        Instant now = Instant.now();
        return jdbcTemplate.update(
                """
                UPDATE subagent_batch_items
                SET status = 'cancelled', error_message = ?, lease_owner = NULL, lease_expires_at = NULL,
                    finished_at = ?, updated_at = ?
                WHERE id = ? AND status IN ('pending', 'running')
                """,
                reason,
                Timestamp.from(now),
                Timestamp.from(now),
                itemId);
    }

    @Override
    public int resetItemForRetry(String itemId) {
        if (itemId == null || itemId.isBlank()) {
            return 0;
        }
        Instant now = Instant.now();
        return jdbcTemplate.update(
                """
                UPDATE subagent_batch_items
                SET status = 'pending', lease_owner = NULL, lease_expires_at = NULL,
                    result_summary = '', error_message = NULL,
                    started_at = NULL, finished_at = NULL, updated_at = ?
                WHERE id = ? AND status IN ('failed', 'cancelled')
                """,
                Timestamp.from(now),
                itemId);
    }

    private static SubagentBatchRecord mapBatch(ResultSet rs, int rowNum) throws SQLException {
        return new SubagentBatchRecord(
                rs.getString("id"),
                rs.getString("user_id"),
                rs.getString("thread_id"),
                rs.getString("run_id"),
                rs.getString("status"),
                rs.getString("summary_text"),
                rs.getString("artifacts_json"),
                rs.getString("acceptance_json"),
                toInstant(rs.getTimestamp("created_at")),
                toInstant(rs.getTimestamp("updated_at")));
    }

    private static SubagentBatchItemRecord mapItem(ResultSet rs, int rowNum) throws SQLException {
        return new SubagentBatchItemRecord(
                rs.getString("id"),
                rs.getString("batch_id"),
                rs.getString("item_key"),
                rs.getString("role_name"),
                rs.getString("model_name"),
                rs.getString("prompt"),
                rs.getString("depends_on_json"),
                rs.getString("status"),
                rs.getString("lease_owner"),
                toInstant(rs.getTimestamp("lease_expires_at")),
                rs.getString("result_summary"),
                rs.getString("sources_json"),
                rs.getString("artifacts_json"),
                rs.getString("error_message"),
                toInstant(rs.getTimestamp("started_at")),
                toInstant(rs.getTimestamp("finished_at")),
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
