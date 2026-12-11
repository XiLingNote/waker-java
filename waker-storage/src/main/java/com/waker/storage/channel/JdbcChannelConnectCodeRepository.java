package com.waker.storage.channel;

import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Timestamp;
import java.time.Instant;
import java.util.Objects;
import java.util.Optional;
import java.util.concurrent.locks.ReentrantLock;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.RowMapper;

/**
 * PostgreSQL / JDBC repository for one-time IM binding codes ({@code channel_connect_codes}).
 */
public class JdbcChannelConnectCodeRepository implements ChannelConnectCodeRepository {

    private static final RowMapper<ChannelConnectCodeRecord> ROW_MAPPER = JdbcChannelConnectCodeRepository::mapRow;

    private final JdbcTemplate jdbcTemplate;
    private final ReentrantLock capLock = new ReentrantLock();

    public JdbcChannelConnectCodeRepository(JdbcTemplate jdbcTemplate) {
        this.jdbcTemplate = Objects.requireNonNull(jdbcTemplate, "jdbcTemplate must not be null");
    }

    @Override
    public boolean createWithinCap(
            String ownerUserId,
            String provider,
            String code,
            Instant expiresAt,
            int maxPending,
            Instant now,
            String metadataJson) {
        Objects.requireNonNull(ownerUserId, "ownerUserId must not be null");
        Objects.requireNonNull(provider, "provider must not be null");
        Objects.requireNonNull(code, "code must not be null");
        Objects.requireNonNull(expiresAt, "expiresAt must not be null");
        Instant refNow = now == null ? Instant.now() : now;

        capLock.lock();
        try {
            jdbcTemplate.update(
                    """
                    DELETE FROM channel_connect_codes
                    WHERE owner_user_id = ? AND provider = ? AND (expires_at <= ? OR consumed_at IS NOT NULL)
                    """,
                    ownerUserId,
                    provider,
                    Timestamp.from(refNow));

            Integer activeCount = jdbcTemplate.queryForObject(
                    """
                    SELECT COUNT(*) FROM channel_connect_codes
                    WHERE owner_user_id = ? AND provider = ? AND consumed_at IS NULL AND expires_at > ?
                    """,
                    Integer.class,
                    ownerUserId,
                    provider,
                    Timestamp.from(refNow));
            if (activeCount != null && activeCount >= maxPending) {
                return false;
            }

            jdbcTemplate.update(
                    """
                    INSERT INTO channel_connect_codes (
                        code, owner_user_id, provider, metadata_json, expires_at, consumed_at, created_at, updated_at
                    ) VALUES (?, ?, ?, ?, ?, NULL, ?, ?)
                    """,
                    code,
                    ownerUserId,
                    provider,
                    metadataJson == null ? "{}" : metadataJson,
                    Timestamp.from(expiresAt),
                    Timestamp.from(refNow),
                    Timestamp.from(refNow));
            return true;
        } finally {
            capLock.unlock();
        }
    }

    @Override
    public Optional<ChannelConnectCodeRecord> consumeCode(String provider, String code, Instant now) {
        if (provider == null || code == null) {
            return Optional.empty();
        }
        Instant refNow = now == null ? Instant.now() : now;
        int updated = jdbcTemplate.update(
                """
                UPDATE channel_connect_codes
                SET consumed_at = ?, updated_at = ?
                WHERE code = ? AND provider = ? AND consumed_at IS NULL AND expires_at > ?
                """,
                Timestamp.from(refNow),
                Timestamp.from(refNow),
                code,
                provider,
                Timestamp.from(refNow));
        if (updated == 0) {
            return Optional.empty();
        }
        return jdbcTemplate.query("SELECT * FROM channel_connect_codes WHERE code = ?", ROW_MAPPER, code).stream()
                .findFirst();
    }

    private static ChannelConnectCodeRecord mapRow(ResultSet rs, int rowNum) throws SQLException {
        return new ChannelConnectCodeRecord(
                rs.getString("code"),
                rs.getString("owner_user_id"),
                rs.getString("provider"),
                rs.getString("metadata_json"),
                toInstant(rs.getTimestamp("expires_at")),
                toInstant(rs.getTimestamp("consumed_at")),
                toInstant(rs.getTimestamp("created_at")),
                toInstant(rs.getTimestamp("updated_at")));
    }

    private static Instant toInstant(Timestamp ts) {
        return ts == null ? null : ts.toInstant();
    }
}
