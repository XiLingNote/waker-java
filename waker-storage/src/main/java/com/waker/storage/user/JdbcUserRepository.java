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
 * PostgreSQL / JDBC implementation of {@link UserRepository}.
 */
public class JdbcUserRepository implements UserRepository {

    private static final RowMapper<UserRecord> ROW_MAPPER = JdbcUserRepository::mapRow;

    private final JdbcTemplate jdbcTemplate;

    public JdbcUserRepository(JdbcTemplate jdbcTemplate) {
        this.jdbcTemplate = Objects.requireNonNull(jdbcTemplate, "jdbcTemplate must not be null");
    }

    @Override
    public long countAll() {
        Long count = jdbcTemplate.queryForObject("SELECT COUNT(*) FROM users", Long.class);
        return count == null ? 0L : count;
    }

    @Override
    public long countActiveAdmins() {
        Long count = jdbcTemplate.queryForObject(
                "SELECT COUNT(*) FROM users WHERE role = 'admin' AND is_active = TRUE", Long.class);
        return count == null ? 0L : count;
    }

    @Override
    public void create(UserRecord user) {
        Objects.requireNonNull(user, "user must not be null");
        Objects.requireNonNull(user.id(), "user.id must not be null");
        Objects.requireNonNull(user.username(), "user.username must not be null");
        Instant now = user.createdAt() != null ? user.createdAt() : Instant.now();
        Instant updated = user.updatedAt() != null ? user.updatedAt() : now;
        try {
            jdbcTemplate.update(
                    """
                    INSERT INTO users (
                        id, username, email, password_hash, role, is_active,
                        token_version, preferences_json, created_at, updated_at
                    ) VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?)
                    """,
                    user.id(),
                    user.username(),
                    user.email(),
                    user.passwordHash(),
                    user.role() == null ? "user" : user.role(),
                    user.active(),
                    user.tokenVersion() <= 0 ? 1 : user.tokenVersion(),
                    user.preferencesJson() == null ? "{}" : user.preferencesJson(),
                    Timestamp.from(now),
                    Timestamp.from(updated));
        } catch (DuplicateKeyException ex) {
            throw new WakerException(ErrorCode.CONFLICT, "User already exists (id, username, or email conflict)", ex);
        }
    }

    @Override
    public Optional<UserRecord> findById(String id) {
        if (id == null) {
            return Optional.empty();
        }
        return jdbcTemplate.query("SELECT * FROM users WHERE id = ?", ROW_MAPPER, id).stream()
                .findFirst();
    }

    @Override
    public Optional<UserRecord> findByUsername(String username) {
        if (username == null) {
            return Optional.empty();
        }
        return jdbcTemplate.query("SELECT * FROM users WHERE username = ?", ROW_MAPPER, username).stream()
                .findFirst();
    }

    @Override
    public Optional<UserRecord> findByEmail(String email) {
        if (email == null) {
            return Optional.empty();
        }
        return jdbcTemplate.query("SELECT * FROM users WHERE email = ?", ROW_MAPPER, email).stream()
                .findFirst();
    }

    @Override
    public int updatePasswordAndBumpTokenVersion(String userId, String newPasswordHash) {
        if (userId == null) {
            return 0;
        }
        return jdbcTemplate.update(
                """
                UPDATE users
                SET password_hash = ?, token_version = token_version + 1, updated_at = ?
                WHERE id = ?
                """,
                newPasswordHash,
                Timestamp.from(Instant.now()),
                userId);
    }

    @Override
    public int bumpTokenVersion(String userId) {
        if (userId == null) {
            return 0;
        }
        return jdbcTemplate.update(
                """
                UPDATE users
                SET token_version = token_version + 1, updated_at = ?
                WHERE id = ?
                """,
                Timestamp.from(Instant.now()),
                userId);
    }

    @Override
    public int setActive(String userId, boolean active) {
        if (userId == null) {
            return 0;
        }
        return jdbcTemplate.update(
                """
                UPDATE users
                SET is_active = ?, updated_at = ?
                WHERE id = ?
                """,
                active,
                Timestamp.from(Instant.now()),
                userId);
    }

    @Override
    public Optional<String> findPreferencesJson(String userId) {
        if (userId == null) {
            return Optional.empty();
        }
        return jdbcTemplate
                .query(
                        "SELECT preferences_json FROM users WHERE id = ?",
                        (rs, rowNum) -> rs.getString("preferences_json"),
                        userId)
                .stream()
                .findFirst();
    }

    @Override
    public int updatePreferencesJson(String userId, String preferencesJson) {
        if (userId == null) {
            return 0;
        }
        String normalized = (preferencesJson == null || preferencesJson.isBlank()) ? "{}" : preferencesJson;
        return jdbcTemplate.update(
                """
                UPDATE users
                SET preferences_json = ?, updated_at = ?
                WHERE id = ?
                """,
                normalized,
                Timestamp.from(Instant.now()),
                userId);
    }

    @Override
    public List<UserRecord> listAll() {
        return jdbcTemplate.query("SELECT * FROM users ORDER BY created_at ASC", ROW_MAPPER);
    }

    private static UserRecord mapRow(ResultSet rs, int rowNum) throws SQLException {
        return new UserRecord(
                rs.getString("id"),
                rs.getString("username"),
                rs.getString("email"),
                rs.getString("password_hash"),
                rs.getString("role"),
                rs.getBoolean("is_active"),
                rs.getInt("token_version"),
                rs.getString("preferences_json"),
                toInstant(rs.getTimestamp("created_at")),
                toInstant(rs.getTimestamp("updated_at")));
    }

    private static Instant toInstant(Timestamp ts) {
        return ts == null ? null : ts.toInstant();
    }
}
