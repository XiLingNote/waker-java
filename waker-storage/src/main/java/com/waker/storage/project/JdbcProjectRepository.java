package com.waker.storage.project;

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
 * PostgreSQL / JDBC implementation of {@link ProjectRepository} enforcing per-user ownership isolation.
 */
public class JdbcProjectRepository implements ProjectRepository {

    private static final RowMapper<ProjectRecord> ROW_MAPPER = JdbcProjectRepository::mapRow;

    private final JdbcTemplate jdbcTemplate;

    public JdbcProjectRepository(JdbcTemplate jdbcTemplate) {
        this.jdbcTemplate = Objects.requireNonNull(jdbcTemplate, "jdbcTemplate must not be null");
    }

    @Override
    public void create(ProjectRecord project) {
        Objects.requireNonNull(project, "project must not be null");
        Instant now = project.createdAt() != null ? project.createdAt() : Instant.now();
        Instant updated = project.updatedAt() != null ? project.updatedAt() : now;
        jdbcTemplate.update(
                """
                INSERT INTO projects (
                    id, user_id, name, description, instructions, is_archived,
                    memory_enabled, metadata_json, created_at, updated_at
                ) VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?)
                """,
                project.id(),
                project.userId(),
                project.name(),
                project.description() == null ? "" : project.description(),
                project.instructions() == null ? "" : project.instructions(),
                project.archived(),
                project.memoryEnabled(),
                project.metadataJson() == null ? "{}" : project.metadataJson(),
                Timestamp.from(now),
                Timestamp.from(updated));
    }

    @Override
    public Optional<ProjectRecord> findById(String id) {
        if (id == null) {
            return Optional.empty();
        }
        return jdbcTemplate.query("SELECT * FROM projects WHERE id = ?", ROW_MAPPER, id).stream()
                .findFirst();
    }

    @Override
    public Optional<ProjectRecord> findByIdAndUser(String id, String userId) {
        if (id == null || userId == null) {
            return Optional.empty();
        }
        return jdbcTemplate
                .query("SELECT * FROM projects WHERE id = ? AND user_id = ?", ROW_MAPPER, id, userId)
                .stream()
                .findFirst();
    }

    @Override
    public List<ProjectRecord> listByUser(String userId, Boolean archivedFilter) {
        if (archivedFilter == null) {
            return jdbcTemplate.query(
                    "SELECT * FROM projects WHERE user_id = ? ORDER BY updated_at DESC", ROW_MAPPER, userId);
        }
        return jdbcTemplate.query(
                "SELECT * FROM projects WHERE user_id = ? AND is_archived = ? ORDER BY updated_at DESC",
                ROW_MAPPER,
                userId,
                archivedFilter);
    }

    @Override
    public int update(
            String id, String userId, String name, String description, String instructions, String metadataJson) {
        return jdbcTemplate.update(
                """
                UPDATE projects
                SET name = ?, description = ?, instructions = ?, metadata_json = ?, updated_at = ?
                WHERE id = ? AND user_id = ?
                """,
                name,
                description == null ? "" : description,
                instructions == null ? "" : instructions,
                metadataJson == null ? "{}" : metadataJson,
                Timestamp.from(Instant.now()),
                id,
                userId);
    }

    @Override
    public int updateArchived(String id, String userId, boolean archived) {
        return jdbcTemplate.update(
                """
                UPDATE projects
                SET is_archived = ?, updated_at = ?
                WHERE id = ? AND user_id = ?
                """,
                archived,
                Timestamp.from(Instant.now()),
                id,
                userId);
    }

    @Override
    public int updateMemoryEnabled(String id, String userId, boolean memoryEnabled) {
        return jdbcTemplate.update(
                """
                UPDATE projects
                SET memory_enabled = ?, updated_at = ?
                WHERE id = ? AND user_id = ?
                """,
                memoryEnabled,
                Timestamp.from(Instant.now()),
                id,
                userId);
    }

    @Override
    public int updateInstructions(String id, String userId, String instructions) {
        return jdbcTemplate.update(
                """
                UPDATE projects
                SET instructions = ?, updated_at = ?
                WHERE id = ? AND user_id = ?
                """,
                instructions == null ? "" : instructions,
                Timestamp.from(Instant.now()),
                id,
                userId);
    }

    @Override
    public int delete(String id, String userId) {
        return jdbcTemplate.update("DELETE FROM projects WHERE id = ? AND user_id = ?", id, userId);
    }

    private static ProjectRecord mapRow(ResultSet rs, int rowNum) throws SQLException {
        return new ProjectRecord(
                rs.getString("id"),
                rs.getString("user_id"),
                rs.getString("name"),
                rs.getString("description"),
                rs.getString("instructions"),
                rs.getBoolean("is_archived"),
                rs.getBoolean("memory_enabled"),
                rs.getString("metadata_json"),
                toInstant(rs.getTimestamp("created_at")),
                toInstant(rs.getTimestamp("updated_at")));
    }

    private static Instant toInstant(Timestamp ts) {
        return ts == null ? null : ts.toInstant();
    }
}
