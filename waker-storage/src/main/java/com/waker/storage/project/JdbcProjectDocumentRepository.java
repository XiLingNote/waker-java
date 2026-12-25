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
 * PostgreSQL / JDBC implementation of {@link ProjectDocumentRepository}.
 */
public class JdbcProjectDocumentRepository implements ProjectDocumentRepository {

    private static final RowMapper<ProjectDocumentRecord> ROW_MAPPER = JdbcProjectDocumentRepository::mapRow;

    private final JdbcTemplate jdbcTemplate;

    public JdbcProjectDocumentRepository(JdbcTemplate jdbcTemplate) {
        this.jdbcTemplate = Objects.requireNonNull(jdbcTemplate, "jdbcTemplate must not be null");
    }

    @Override
    public void create(ProjectDocumentRecord doc) {
        Objects.requireNonNull(doc, "doc must not be null");
        Instant now = doc.createdAt() != null ? doc.createdAt() : Instant.now();
        Instant updated = doc.updatedAt() != null ? doc.updatedAt() : now;
        jdbcTemplate.update(
                """
                INSERT INTO project_documents (
                    id, project_id, user_id, name, size_bytes, sha256, mime_type,
                    stored_relpath, markdown_relpath, summary,
                    source_thread_id, source_kind, source_name,
                    trashed_at, trash_origin_project_id, trash_origin_project_name,
                    created_at, updated_at
                ) VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)
                """,
                doc.id(),
                doc.projectId(),
                doc.userId(),
                doc.name(),
                doc.sizeBytes(),
                doc.sha256(),
                doc.mimeType() == null ? "application/octet-stream" : doc.mimeType(),
                doc.storedRelpath(),
                doc.markdownRelpath(),
                doc.summary(),
                doc.sourceThreadId(),
                doc.sourceKind(),
                doc.sourceName(),
                toTimestamp(doc.trashedAt()),
                doc.trashOriginProjectId(),
                doc.trashOriginProjectName(),
                Timestamp.from(now),
                Timestamp.from(updated));
    }

    @Override
    public Optional<ProjectDocumentRecord> findActiveByIdAndProject(String id, String projectId, String userId) {
        return jdbcTemplate
                .query(
                        """
                        SELECT * FROM project_documents
                        WHERE id = ? AND project_id = ? AND user_id = ? AND trashed_at IS NULL
                        """,
                        ROW_MAPPER,
                        id,
                        projectId,
                        userId)
                .stream()
                .findFirst();
    }

    @Override
    public Optional<ProjectDocumentRecord> findActiveByProjectAndSha256(
            String projectId, String userId, String sha256) {
        return jdbcTemplate
                .query(
                        """
                        SELECT * FROM project_documents
                        WHERE project_id = ? AND user_id = ? AND sha256 = ? AND trashed_at IS NULL
                        ORDER BY created_at ASC
                        LIMIT 1
                        """,
                        ROW_MAPPER,
                        projectId,
                        userId,
                        sha256)
                .stream()
                .findFirst();
    }

    @Override
    public List<ProjectDocumentRecord> listActiveByProject(String projectId, String userId, int limit, int offset) {
        int safeLimit = Math.max(1, Math.min(limit, 500));
        int safeOffset = Math.max(0, offset);
        return jdbcTemplate.query(
                """
                SELECT * FROM project_documents
                WHERE project_id = ? AND user_id = ? AND trashed_at IS NULL
                ORDER BY created_at DESC
                LIMIT ? OFFSET ?
                """,
                ROW_MAPPER,
                projectId,
                userId,
                safeLimit,
                safeOffset);
    }

    @Override
    public List<ProjectDocumentRecord> listActiveByUser(String userId, int limit, int offset) {
        int safeLimit = Math.max(1, Math.min(limit, 500));
        int safeOffset = Math.max(0, offset);
        return jdbcTemplate.query(
                """
                SELECT pd.* FROM project_documents pd
                LEFT JOIN projects p ON p.id = pd.project_id
                WHERE pd.user_id = ? AND pd.trashed_at IS NULL AND (p.id IS NULL OR p.archived = FALSE)
                ORDER BY pd.created_at DESC
                LIMIT ? OFFSET ?
                """,
                ROW_MAPPER,
                userId,
                safeLimit,
                safeOffset);
    }

    @Override
    public int countActiveByProject(String projectId, String userId) {
        Integer count = jdbcTemplate.queryForObject(
                """
                SELECT COUNT(*) FROM project_documents
                WHERE project_id = ? AND user_id = ? AND trashed_at IS NULL
                """,
                Integer.class,
                projectId,
                userId);
        return count == null ? 0 : count;
    }

    @Override
    public int updateSummary(String id, String summary) {
        return jdbcTemplate.update(
                "UPDATE project_documents SET summary = ?, updated_at = ? WHERE id = ?",
                summary,
                Timestamp.from(Instant.now()),
                id);
    }

    @Override
    public int moveToTrash(String id, String projectId, String userId, String originProjectName) {
        Instant now = Instant.now();
        return jdbcTemplate.update(
                """
                UPDATE project_documents
                SET trashed_at = ?, trash_origin_project_id = ?, trash_origin_project_name = ?, updated_at = ?
                WHERE id = ? AND project_id = ? AND user_id = ? AND trashed_at IS NULL
                """,
                Timestamp.from(now),
                projectId,
                originProjectName,
                Timestamp.from(now),
                id,
                projectId,
                userId);
    }

    @Override
    public Optional<ProjectDocumentRecord> findTrashedByIdAndUser(String id, String userId) {
        return jdbcTemplate
                .query(
                        """
                        SELECT * FROM project_documents
                        WHERE id = ? AND user_id = ? AND trashed_at IS NOT NULL
                        """,
                        ROW_MAPPER,
                        id,
                        userId)
                .stream()
                .findFirst();
    }

    @Override
    public List<ProjectDocumentRecord> listTrashedByUser(String userId, int limit, int offset) {
        int safeLimit = Math.max(1, Math.min(limit, 1000));
        int safeOffset = Math.max(0, offset);
        return jdbcTemplate.query(
                """
                SELECT * FROM project_documents
                WHERE user_id = ? AND trashed_at IS NOT NULL
                ORDER BY trashed_at DESC
                LIMIT ? OFFSET ?
                """,
                ROW_MAPPER,
                userId,
                safeLimit,
                safeOffset);
    }

    @Override
    public int countTrashedByUser(String userId) {
        Integer count = jdbcTemplate.queryForObject(
                "SELECT COUNT(*) FROM project_documents WHERE user_id = ? AND trashed_at IS NOT NULL",
                Integer.class,
                userId);
        return count == null ? 0 : count;
    }

    @Override
    public int restoreFromTrash(String id, String userId, String targetProjectId) {
        return jdbcTemplate.update(
                """
                UPDATE project_documents
                SET project_id = ?, trashed_at = NULL, trash_origin_project_id = NULL,
                    trash_origin_project_name = NULL, updated_at = ?
                WHERE id = ? AND user_id = ? AND trashed_at IS NOT NULL
                """,
                targetProjectId,
                Timestamp.from(Instant.now()),
                id,
                userId);
    }

    @Override
    public List<ProjectDocumentRecord> listExpiredTrashed(String userId, Instant cutoff) {
        return jdbcTemplate.query(
                """
                SELECT * FROM project_documents
                WHERE user_id = ? AND trashed_at IS NOT NULL AND trashed_at < ?
                """,
                ROW_MAPPER,
                userId,
                Timestamp.from(cutoff));
    }

    @Override
    public int deleteHardByIdAndUser(String id, String userId) {
        return jdbcTemplate.update("DELETE FROM project_documents WHERE id = ? AND user_id = ?", id, userId);
    }

    @Override
    public long countReferencesToStoredPath(String storedRelpath) {
        Long count = jdbcTemplate.queryForObject(
                "SELECT COUNT(*) FROM project_documents WHERE stored_relpath = ?", Long.class, storedRelpath);
        return count == null ? 0L : count;
    }

    private static ProjectDocumentRecord mapRow(ResultSet rs, int rowNum) throws SQLException {
        return new ProjectDocumentRecord(
                rs.getString("id"),
                rs.getString("project_id"),
                rs.getString("user_id"),
                rs.getString("name"),
                rs.getLong("size_bytes"),
                rs.getString("sha256"),
                rs.getString("mime_type"),
                rs.getString("stored_relpath"),
                rs.getString("markdown_relpath"),
                rs.getString("summary"),
                rs.getString("source_thread_id"),
                rs.getString("source_kind"),
                rs.getString("source_name"),
                toInstant(rs.getTimestamp("trashed_at")),
                rs.getString("trash_origin_project_id"),
                rs.getString("trash_origin_project_name"),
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
