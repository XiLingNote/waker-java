package com.waker.storage.memory;

import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Timestamp;
import java.time.Instant;
import java.util.List;
import java.util.Objects;
import java.util.Optional;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.RowMapper;

/**
 * PostgreSQL / JDBC implementation of {@link MemoryRepository}.
 */
public class JdbcMemoryRepository implements MemoryRepository {

    private static final RowMapper<MemoryRecord> ROW_MAPPER = JdbcMemoryRepository::mapRow;

    private final JdbcTemplate jdbcTemplate;

    public JdbcMemoryRepository(JdbcTemplate jdbcTemplate) {
        this.jdbcTemplate = Objects.requireNonNull(jdbcTemplate, "jdbcTemplate must not be null");
    }

    @Override
    public void create(MemoryRecord record) {
        Objects.requireNonNull(record, "record must not be null");
        Instant now = record.createdAt() != null ? record.createdAt() : Instant.now();
        Instant updated = record.updatedAt() != null ? record.updatedAt() : now;
        Instant accessed = record.lastAccessedAt() != null ? record.lastAccessedAt() : now;
        jdbcTemplate.update(
                """
                INSERT INTO memories (
                    id, user_id, agent_name, project_id, scope, fact_text,
                    confidence, correction_boost, half_life_days,
                    last_accessed_at, metadata_json, created_at, updated_at
                ) VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)
                """,
                record.id(),
                record.userId(),
                record.agentName() == null || record.agentName().isBlank() ? "default" : record.agentName(),
                record.projectId(),
                record.scope() == null || record.scope().isBlank() ? "global" : record.scope(),
                record.factText(),
                record.confidence(),
                record.correctionBoost(),
                record.halfLifeDays() <= 0.0 ? 30.0 : record.halfLifeDays(),
                Timestamp.from(accessed),
                record.metadataJson() == null ? "{}" : record.metadataJson(),
                Timestamp.from(now),
                Timestamp.from(updated));
    }

    @Override
    public Optional<MemoryRecord> findById(String id) {
        if (id == null) {
            return Optional.empty();
        }
        return jdbcTemplate.query("SELECT * FROM memories WHERE id = ?", ROW_MAPPER, id).stream()
                .findFirst();
    }

    @Override
    public List<MemoryRecord> listGlobal(String userId, String agentName) {
        String safeAgent = (agentName == null || agentName.isBlank()) ? "default" : agentName;
        return jdbcTemplate.query(
                """
                SELECT * FROM memories
                WHERE user_id = ? AND agent_name = ? AND scope = 'global'
                ORDER BY updated_at DESC
                """,
                ROW_MAPPER,
                userId,
                safeAgent);
    }

    @Override
    public List<MemoryRecord> listByProject(String userId, String projectId) {
        return jdbcTemplate.query(
                """
                SELECT * FROM memories
                WHERE user_id = ? AND project_id = ? AND scope = 'project'
                ORDER BY updated_at DESC
                """,
                ROW_MAPPER,
                userId,
                projectId);
    }

    @Override
    public List<MemoryRecord> listByUserAndScope(String userId, String scope) {
        return jdbcTemplate.query(
                """
                SELECT * FROM memories
                WHERE user_id = ? AND scope = ?
                ORDER BY last_accessed_at DESC
                """,
                ROW_MAPPER,
                userId,
                scope);
    }

    @Override
    public int updateFact(String id, String userId, String factText, double confidence, double correctionBoost) {
        Instant now = Instant.now();
        return jdbcTemplate.update(
                """
                UPDATE memories
                SET fact_text = ?, confidence = ?, correction_boost = ?, last_accessed_at = ?, updated_at = ?
                WHERE id = ? AND user_id = ?
                """,
                factText,
                confidence,
                correctionBoost,
                Timestamp.from(now),
                Timestamp.from(now),
                id,
                userId);
    }

    @Override
    public int touchAccessed(String id, Instant accessedAt) {
        Instant ts = accessedAt == null ? Instant.now() : accessedAt;
        return jdbcTemplate.update(
                "UPDATE memories SET last_accessed_at = ?, updated_at = ? WHERE id = ?",
                Timestamp.from(ts),
                Timestamp.from(ts),
                id);
    }

    @Override
    public int deleteById(String id, String userId) {
        return jdbcTemplate.update("DELETE FROM memories WHERE id = ? AND user_id = ?", id, userId);
    }

    @Override
    public int deleteByIds(List<String> ids) {
        if (ids == null || ids.isEmpty()) {
            return 0;
        }
        int deleted = 0;
        for (String id : ids) {
            if (id != null) {
                deleted += jdbcTemplate.update("DELETE FROM memories WHERE id = ?", id);
            }
        }
        return deleted;
    }

    private static MemoryRecord mapRow(ResultSet rs, int rowNum) throws SQLException {
        return new MemoryRecord(
                rs.getString("id"),
                rs.getString("user_id"),
                rs.getString("agent_name"),
                rs.getString("project_id"),
                rs.getString("scope"),
                rs.getString("fact_text"),
                rs.getDouble("confidence"),
                rs.getDouble("correction_boost"),
                rs.getDouble("half_life_days"),
                toInstant(rs.getTimestamp("last_accessed_at")),
                rs.getString("metadata_json"),
                toInstant(rs.getTimestamp("created_at")),
                toInstant(rs.getTimestamp("updated_at")));
    }

    private static Instant toInstant(Timestamp ts) {
        return ts == null ? null : ts.toInstant();
    }
}
