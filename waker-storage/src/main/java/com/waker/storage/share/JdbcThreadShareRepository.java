package com.waker.storage.share;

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
 * PostgreSQL / JDBC implementation of {@link ThreadShareRepository}.
 */
public class JdbcThreadShareRepository implements ThreadShareRepository {

    private static final RowMapper<ThreadShareRecord> ROW_MAPPER = JdbcThreadShareRepository::mapRow;

    private final JdbcTemplate jdbcTemplate;

    public JdbcThreadShareRepository(JdbcTemplate jdbcTemplate) {
        this.jdbcTemplate = Objects.requireNonNull(jdbcTemplate, "jdbcTemplate must not be null");
    }

    @Override
    public void create(ThreadShareRecord share) {
        Objects.requireNonNull(share, "share must not be null");
        Instant now = share.createdAt() != null ? share.createdAt() : Instant.now();
        Instant updated = share.updatedAt() != null ? share.updatedAt() : now;
        try {
            jdbcTemplate.update(
                    """
                    INSERT INTO thread_shares (
                        id, share_token, thread_id, user_id, checkpoint_id, seq_no,
                        snapshot_json, artifacts_json, expires_at, revoked_at, created_at, updated_at
                    ) VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)
                    """,
                    share.id(),
                    share.shareToken(),
                    share.threadId(),
                    share.userId(),
                    share.checkpointId(),
                    share.seqNo(),
                    share.snapshotJson() == null ? "{}" : share.snapshotJson(),
                    share.artifactsJson() == null ? "[]" : share.artifactsJson(),
                    Timestamp.from(share.expiresAt()),
                    toTimestamp(share.revokedAt()),
                    Timestamp.from(now),
                    Timestamp.from(updated));
        } catch (DuplicateKeyException ex) {
            throw new WakerException(ErrorCode.CONFLICT, "Thread share already exists: " + share.id(), ex);
        }
    }

    @Override
    public int countActive(String threadId, String userId, Instant now) {
        if (threadId == null || userId == null || now == null) {
            return 0;
        }
        Integer count = jdbcTemplate.queryForObject(
                """
                SELECT COUNT(*) FROM thread_shares
                WHERE thread_id = ? AND user_id = ? AND revoked_at IS NULL AND expires_at > ?
                """,
                Integer.class,
                threadId,
                userId,
                Timestamp.from(now));
        return count == null ? 0 : count;
    }

    @Override
    public List<ThreadShareRecord> listOwned(String threadId, String userId) {
        if (threadId == null || userId == null) {
            return List.of();
        }
        return jdbcTemplate.query(
                """
                SELECT * FROM thread_shares
                WHERE thread_id = ? AND user_id = ? AND revoked_at IS NULL
                ORDER BY created_at DESC
                """,
                ROW_MAPPER,
                threadId,
                userId);
    }

    @Override
    public Optional<ThreadShareRecord> findActiveByToken(String shareToken, Instant now) {
        if (shareToken == null || shareToken.isBlank() || now == null) {
            return Optional.empty();
        }
        return jdbcTemplate
                .query(
                        """
                        SELECT * FROM thread_shares
                        WHERE share_token = ? AND revoked_at IS NULL AND expires_at > ?
                        """,
                        ROW_MAPPER,
                        shareToken,
                        Timestamp.from(now))
                .stream()
                .findFirst();
    }

    @Override
    public int revoke(String threadId, String shareId, String userId) {
        if (threadId == null || shareId == null || userId == null) {
            return 0;
        }
        Instant now = Instant.now();
        return jdbcTemplate.update(
                """
                UPDATE thread_shares
                SET revoked_at = ?, updated_at = ?
                WHERE id = ? AND thread_id = ? AND user_id = ? AND revoked_at IS NULL
                """,
                Timestamp.from(now),
                Timestamp.from(now),
                shareId,
                threadId,
                userId);
    }

    private static ThreadShareRecord mapRow(ResultSet rs, int rowNum) throws SQLException {
        return new ThreadShareRecord(
                rs.getString("id"),
                rs.getString("share_token"),
                rs.getString("thread_id"),
                rs.getString("user_id"),
                rs.getString("checkpoint_id"),
                rs.getLong("seq_no"),
                rs.getString("snapshot_json"),
                rs.getString("artifacts_json"),
                toInstant(rs.getTimestamp("expires_at")),
                toInstant(rs.getTimestamp("revoked_at")),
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
