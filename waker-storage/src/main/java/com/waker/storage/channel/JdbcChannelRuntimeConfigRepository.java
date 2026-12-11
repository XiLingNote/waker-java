package com.waker.storage.channel;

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
 * PostgreSQL / JDBC repository for {@code channel_runtime_configs}, supporting optimistic version updates
 * and transparent field-level secret encryption via {@link ChannelSecretCrypto}.
 */
public class JdbcChannelRuntimeConfigRepository implements ChannelRuntimeConfigRepository {

    private final JdbcTemplate jdbcTemplate;
    private final ChannelSecretCrypto secretCrypto;
    private final RowMapper<ChannelRuntimeConfigRecord> rowMapper;

    public JdbcChannelRuntimeConfigRepository(JdbcTemplate jdbcTemplate) {
        this(jdbcTemplate, ChannelSecretCrypto.noop());
    }

    public JdbcChannelRuntimeConfigRepository(JdbcTemplate jdbcTemplate, ChannelSecretCrypto secretCrypto) {
        this.jdbcTemplate = Objects.requireNonNull(jdbcTemplate, "jdbcTemplate must not be null");
        this.secretCrypto = secretCrypto == null ? ChannelSecretCrypto.noop() : secretCrypto;
        this.rowMapper = this::mapRow;
    }

    @Override
    public ChannelRuntimeConfigRecord save(String provider, boolean enabled, String configJson) {
        Objects.requireNonNull(provider, "provider must not be null");
        Instant now = Instant.now();
        String encryptedJson = secretCrypto.encryptSensitiveJson(configJson == null ? "{}" : configJson);
        int updated = jdbcTemplate.update(
                """
                UPDATE channel_runtime_configs
                SET enabled = ?, config_json = ?, version = version + 1, updated_at = ?
                WHERE provider = ?
                """,
                enabled,
                encryptedJson,
                Timestamp.from(now),
                provider);
        if (updated == 0) {
            try {
                jdbcTemplate.update(
                        """
                        INSERT INTO channel_runtime_configs (
                            provider, enabled, config_json, version, created_at, updated_at
                        ) VALUES (?, ?, ?, 1, ?, ?)
                        """,
                        provider,
                        enabled,
                        encryptedJson,
                        Timestamp.from(now),
                        Timestamp.from(now));
            } catch (DuplicateKeyException ex) {
                jdbcTemplate.update(
                        """
                        UPDATE channel_runtime_configs
                        SET enabled = ?, config_json = ?, version = version + 1, updated_at = ?
                        WHERE provider = ?
                        """,
                        enabled,
                        encryptedJson,
                        Timestamp.from(now),
                        provider);
            }
        }
        return findByProvider(provider).orElseThrow();
    }

    @Override
    public Optional<ChannelRuntimeConfigRecord> saveIfVersion(
            String provider, boolean enabled, String configJson, long expectedVersion) {
        Objects.requireNonNull(provider, "provider must not be null");
        Instant now = Instant.now();
        String encryptedJson = secretCrypto.encryptSensitiveJson(configJson == null ? "{}" : configJson);
        if (expectedVersion <= 0) {
            try {
                jdbcTemplate.update(
                        """
                        INSERT INTO channel_runtime_configs (
                            provider, enabled, config_json, version, created_at, updated_at
                        ) VALUES (?, ?, ?, 1, ?, ?)
                        """,
                        provider,
                        enabled,
                        encryptedJson,
                        Timestamp.from(now),
                        Timestamp.from(now));
                return findByProvider(provider);
            } catch (DuplicateKeyException ex) {
                return Optional.empty();
            }
        }
        int updated = jdbcTemplate.update(
                """
                UPDATE channel_runtime_configs
                SET enabled = ?, config_json = ?, version = version + 1, updated_at = ?
                WHERE provider = ? AND version = ?
                """,
                enabled,
                encryptedJson,
                Timestamp.from(now),
                provider,
                expectedVersion);
        if (updated == 0) {
            return Optional.empty();
        }
        return findByProvider(provider);
    }

    @Override
    public Optional<ChannelRuntimeConfigRecord> findByProvider(String provider) {
        if (provider == null) {
            return Optional.empty();
        }
        return jdbcTemplate
                .query("SELECT * FROM channel_runtime_configs WHERE provider = ?", rowMapper, provider)
                .stream()
                .findFirst();
    }

    @Override
    public List<ChannelRuntimeConfigRecord> listAll() {
        return jdbcTemplate.query("SELECT * FROM channel_runtime_configs ORDER BY provider ASC", rowMapper);
    }

    @Override
    public int deleteByProvider(String provider) {
        if (provider == null) {
            return 0;
        }
        return jdbcTemplate.update("DELETE FROM channel_runtime_configs WHERE provider = ?", provider);
    }

    private ChannelRuntimeConfigRecord mapRow(ResultSet rs, int rowNum) throws SQLException {
        String rawJson = rs.getString("config_json");
        String decrypted = secretCrypto.decryptSensitiveJson(rawJson);
        return new ChannelRuntimeConfigRecord(
                rs.getString("provider"),
                rs.getBoolean("enabled"),
                decrypted,
                rs.getLong("version"),
                toInstant(rs.getTimestamp("created_at")),
                toInstant(rs.getTimestamp("updated_at")));
    }

    private static Instant toInstant(Timestamp ts) {
        return ts == null ? null : ts.toInstant();
    }
}
