package com.waker.storage.user;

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
 * PostgreSQL / JDBC implementation of {@link PatRepository}.
 */
public class JdbcPatRepository implements PatRepository {

    private static final RowMapper<PatRecord> ROW_MAPPER = JdbcPatRepository::mapRow;

    private final JdbcTemplate jdbcTemplate;

    public JdbcPatRepository(JdbcTemplate jdbcTemplate) {
        this.jdbcTemplate = Objects.requireNonNull(jdbcTemplate, "jdbcTemplate must not be null");
    }

    @Override
    public void create(PatRecord pat) {
        Objects.requireNonNull(pat, "pat must not be null");
        Objects.requireNonNull(pat.id(), "pat.id must not be null");
        Objects.requireNonNull(pat.tokenDigest(), "pat.tokenDigest must not be null");
        Instant now = pat.createdAt() != null ? pat.createdAt() : Instant.now();
        Instant updated = pat.updatedAt() != null ? pat.updatedAt() : now;
        try {
            jdbcTemplate.update(
                    """
                    INSERT INTO pats (
                        id, user_id, name, token_prefix, token_digest, scopes_json,
                        last_used_at, expires_at, revoked_at, created_at, updated_at
                    ) VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)
                    """,
                    pat.id(),
                    pat.userId(),
                    pat.name(),
                    pat.tokenPrefix(),
                    pat.tokenDigest(),
                    pat.scopesJson() == null ? "[]" : pat.scopesJson(),
                    toTimestamp(pat.lastUsedAt()),
                    toTimestamp(pat.expiresAt()),
                    toTimestamp(pat.revokedAt()),
                    Timestamp.from(now),
                    Timestamp.from(updated));
        } catch (DuplicateKeyException ex) {
            throw new WakerException(ErrorCode.CONFLICT, "PAT already exists (id or digest conflict)", ex);
        }
    }

    @Override
    public Optional<PatRecord> findByDigest(String tokenDigest) {
        if (tokenDigest == null) {
            return Optional.empty();
        }
        return jdbcTemplate.query("SELECT * FROM pats WHERE token_digest = ?", ROW_MAPPER, tokenDigest).stream()
                .findFirst();
    }

    @Override
    public List<PatRecord> listByUser(String userId) {
        if (userId == null) {
            return List.of();
        }
        return jdbcTemplate.query("SELECT * FROM pats WHERE user_id = ? ORDER BY created_at DESC", ROW_MAPPER, userId);
    }

    @Override
    public int touchLastUsed(String patId) {
        if (patId == null) {
            return 0;
        }
        Instant now = Instant.now();
        return jdbcTemplate.update(
                "UPDATE pats SET last_used_at = ?, updated_at = ? WHERE id = ?",
                Timestamp.from(now),
                Timestamp.from(now),
                patId);
    }

    @Override
    public int revoke(String patId, String userId) {
        if (patId == null || userId == null) {
            return 0;
        }
        Instant now = Instant.now();
        return jdbcTemplate.update(
                """
                UPDATE pats
                SET revoked_at = ?, updated_at = ?
                WHERE id = ? AND user_id = ? AND revoked_at IS NULL
                """,
                Timestamp.from(now),
                Timestamp.from(now),
                patId,
                userId);
    }

    private static PatRecord mapRow(ResultSet rs, int rowNum) throws SQLException {
        return new PatRecord(
                rs.getString("id"),
                rs.getString("user_id"),
                rs.getString("name"),
                rs.getString("token_prefix"),
                rs.getString("token_digest"),
                rs.getString("scopes_json"),
                toInstant(rs.getTimestamp("last_used_at")),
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
