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
 * PostgreSQL / JDBC repository for {@code channel_connections}.
 */
public class JdbcChannelConnectionRepository implements ChannelConnectionRepository {

    private static final RowMapper<ChannelConnectionRecord> ROW_MAPPER = JdbcChannelConnectionRepository::mapRow;

    private final JdbcTemplate jdbcTemplate;

    public JdbcChannelConnectionRepository(JdbcTemplate jdbcTemplate) {
        this.jdbcTemplate = Objects.requireNonNull(jdbcTemplate, "jdbcTemplate must not be null");
    }

    @Override
    public ChannelConnectionRecord upsertConnected(
            String ownerUserId,
            String provider,
            String externalAccountId,
            String externalAccountName,
            String workspaceId,
            String workspaceName,
            String scopesJson,
            String metadataJson) {
        Objects.requireNonNull(ownerUserId, "ownerUserId must not be null");
        Objects.requireNonNull(provider, "provider must not be null");
        Objects.requireNonNull(externalAccountId, "externalAccountId must not be null");

        Instant now = Instant.now();
        String safeScopes = scopesJson == null ? "[]" : scopesJson;
        String safeMeta = metadataJson == null ? "{}" : metadataJson;
        int updated = updateExisting(
                ownerUserId,
                provider,
                externalAccountId,
                externalAccountName,
                workspaceId,
                workspaceName,
                safeScopes,
                safeMeta,
                now);
        if (updated == 0) {
            String id = UUID.randomUUID().toString();
            try {
                jdbcTemplate.update(
                        """
                        INSERT INTO channel_connections (
                            id, owner_user_id, provider, status, external_account_id, external_account_name,
                            workspace_id, workspace_name, scopes_json, metadata_json, created_at, updated_at
                        ) VALUES (?, ?, ?, 'connected', ?, ?, ?, ?, ?, ?, ?, ?)
                        """,
                        id,
                        ownerUserId,
                        provider,
                        externalAccountId,
                        externalAccountName,
                        workspaceId,
                        workspaceName,
                        safeScopes,
                        safeMeta,
                        Timestamp.from(now),
                        Timestamp.from(now));
            } catch (DuplicateKeyException ex) {
                updateExisting(
                        ownerUserId,
                        provider,
                        externalAccountId,
                        externalAccountName,
                        workspaceId,
                        workspaceName,
                        safeScopes,
                        safeMeta,
                        now);
            }
        }
        return findByProviderAndExternalAccount(provider, externalAccountId).orElseThrow();
    }

    private int updateExisting(
            String ownerUserId,
            String provider,
            String externalAccountId,
            String externalAccountName,
            String workspaceId,
            String workspaceName,
            String safeScopes,
            String safeMeta,
            Instant now) {
        return jdbcTemplate.update(
                """
                UPDATE channel_connections
                SET owner_user_id = ?, status = 'connected', external_account_name = ?,
                    workspace_id = ?, workspace_name = ?, scopes_json = ?, metadata_json = ?, updated_at = ?
                WHERE provider = ? AND external_account_id = ?
                """,
                ownerUserId,
                externalAccountName,
                workspaceId,
                workspaceName,
                safeScopes,
                safeMeta,
                Timestamp.from(now),
                provider,
                externalAccountId);
    }

    @Override
    public Optional<ChannelConnectionRecord> findByProviderAndExternalAccount(
            String provider, String externalAccountId) {
        if (provider == null || externalAccountId == null) {
            return Optional.empty();
        }
        return jdbcTemplate
                .query(
                        """
                        SELECT * FROM channel_connections
                        WHERE provider = ? AND external_account_id = ?
                        """,
                        ROW_MAPPER,
                        provider,
                        externalAccountId)
                .stream()
                .findFirst();
    }

    @Override
    public Optional<ChannelConnectionRecord> findConnectedByProviderAndExternalAccount(
            String provider, String externalAccountId) {
        if (provider == null || externalAccountId == null) {
            return Optional.empty();
        }
        return jdbcTemplate
                .query(
                        """
                        SELECT * FROM channel_connections
                        WHERE provider = ? AND external_account_id = ? AND status = 'connected'
                        """,
                        ROW_MAPPER,
                        provider,
                        externalAccountId)
                .stream()
                .findFirst();
    }

    @Override
    public List<ChannelConnectionRecord> listByOwner(String ownerUserId) {
        if (ownerUserId == null) {
            return List.of();
        }
        return jdbcTemplate.query(
                """
                SELECT * FROM channel_connections
                WHERE owner_user_id = ?
                ORDER BY updated_at DESC
                """,
                ROW_MAPPER,
                ownerUserId);
    }

    @Override
    public List<ChannelConnectionRecord> listConnectedByOwnerAndProvider(String ownerUserId, String provider) {
        if (ownerUserId == null || provider == null) {
            return List.of();
        }
        return jdbcTemplate.query(
                """
                SELECT * FROM channel_connections
                WHERE owner_user_id = ? AND provider = ? AND status = 'connected'
                ORDER BY updated_at DESC
                """,
                ROW_MAPPER,
                ownerUserId,
                provider);
    }

    @Override
    public int disconnectByIdAndOwner(String connectionId, String ownerUserId) {
        if (connectionId == null || ownerUserId == null) {
            return 0;
        }
        Instant now = Instant.now();
        return jdbcTemplate.update(
                """
                UPDATE channel_connections
                SET status = 'revoked', updated_at = ?
                WHERE id = ? AND owner_user_id = ? AND status <> 'revoked'
                """,
                Timestamp.from(now),
                connectionId,
                ownerUserId);
    }

    @Override
    public int disconnectAllByProvider(String provider) {
        if (provider == null) {
            return 0;
        }
        Instant now = Instant.now();
        return jdbcTemplate.update(
                """
                UPDATE channel_connections
                SET status = 'revoked', updated_at = ?
                WHERE provider = ? AND status <> 'revoked'
                """,
                Timestamp.from(now),
                provider);
    }

    private static ChannelConnectionRecord mapRow(ResultSet rs, int rowNum) throws SQLException {
        return new ChannelConnectionRecord(
                rs.getString("id"),
                rs.getString("owner_user_id"),
                rs.getString("provider"),
                rs.getString("status"),
                rs.getString("external_account_id"),
                rs.getString("external_account_name"),
                rs.getString("workspace_id"),
                rs.getString("workspace_name"),
                rs.getString("scopes_json"),
                rs.getString("metadata_json"),
                toInstant(rs.getTimestamp("created_at")),
                toInstant(rs.getTimestamp("updated_at")));
    }

    private static Instant toInstant(Timestamp ts) {
        return ts == null ? null : ts.toInstant();
    }
}
