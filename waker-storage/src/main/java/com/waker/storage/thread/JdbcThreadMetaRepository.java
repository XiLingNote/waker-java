package com.waker.storage.thread;

import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Timestamp;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Objects;
import java.util.Optional;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.RowMapper;

/**
 * PostgreSQL / JDBC implementation of {@link ThreadMetaRepository} enforcing per-user isolation.
 */
public class JdbcThreadMetaRepository implements ThreadMetaRepository {

    private static final RowMapper<ThreadMetaRecord> ROW_MAPPER = JdbcThreadMetaRepository::mapRow;

    private final JdbcTemplate jdbcTemplate;

    public JdbcThreadMetaRepository(JdbcTemplate jdbcTemplate) {
        this.jdbcTemplate = Objects.requireNonNull(jdbcTemplate, "jdbcTemplate must not be null");
    }

    @Override
    public void create(ThreadMetaRecord thread) {
        Objects.requireNonNull(thread, "thread must not be null");
        Instant now = thread.createdAt() != null ? thread.createdAt() : Instant.now();
        Instant updated = thread.updatedAt() != null ? thread.updatedAt() : now;
        jdbcTemplate.update(
                """
                INSERT INTO threads_meta (
                    thread_id, user_id, project_id, title, agent_name, status,
                    message_seq, goal_state_json, metadata_json, deleted_at, created_at, updated_at
                ) VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)
                """,
                thread.threadId(),
                thread.userId(),
                thread.projectId(),
                thread.title() == null ? "" : thread.title(),
                thread.agentName() == null || thread.agentName().isBlank() ? "default" : thread.agentName(),
                thread.status() == null || thread.status().isBlank() ? "idle" : thread.status(),
                thread.messageSeq(),
                thread.goalStateJson() == null ? "{}" : thread.goalStateJson(),
                thread.metadataJson() == null ? "{}" : thread.metadataJson(),
                toTimestamp(thread.deletedAt()),
                Timestamp.from(now),
                Timestamp.from(updated));
    }

    @Override
    public Optional<ThreadMetaRecord> findById(String threadId) {
        if (threadId == null) {
            return Optional.empty();
        }
        return jdbcTemplate
                .query("SELECT * FROM threads_meta WHERE thread_id = ? AND deleted_at IS NULL", ROW_MAPPER, threadId)
                .stream()
                .findFirst();
    }

    @Override
    public Optional<ThreadMetaRecord> findByIdAndUser(String threadId, String userId) {
        if (threadId == null || userId == null) {
            return Optional.empty();
        }
        return jdbcTemplate
                .query(
                        "SELECT * FROM threads_meta WHERE thread_id = ? AND user_id = ? AND deleted_at IS NULL",
                        ROW_MAPPER,
                        threadId,
                        userId)
                .stream()
                .findFirst();
    }

    @Override
    public List<ThreadMetaRecord> listByUser(String userId, int limit, int offset) {
        int safeLimit = Math.max(1, Math.min(limit, 200));
        int safeOffset = Math.max(0, offset);
        List<ThreadMetaRecord> rows = jdbcTemplate.query(
                """
                SELECT * FROM threads_meta
                WHERE user_id = ? AND deleted_at IS NULL
                ORDER BY updated_at DESC
                """,
                ROW_MAPPER,
                userId);
        return rows.stream()
                .filter(record -> !ThreadMetaJsonHelper.isInternalSystemThread(record))
                .skip(safeOffset)
                .limit(safeLimit)
                .toList();
    }

    @Override
    public List<ThreadMetaRecord> listByProjectAndUser(String projectId, String userId, int limit, int offset) {
        int safeLimit = Math.max(1, Math.min(limit, 200));
        int safeOffset = Math.max(0, offset);
        List<ThreadMetaRecord> rows = jdbcTemplate.query(
                """
                SELECT * FROM threads_meta
                WHERE project_id = ? AND user_id = ? AND deleted_at IS NULL
                ORDER BY updated_at DESC
                """,
                ROW_MAPPER,
                projectId,
                userId);
        return rows.stream()
                .filter(record -> !ThreadMetaJsonHelper.isInternalSystemThread(record))
                .skip(safeOffset)
                .limit(safeLimit)
                .toList();
    }

    @Override
    public List<ThreadMetaRecord> listByUserFiltered(
            String userId, String projectId, String query, int limit, int offset) {
        return listByUserFiltered(userId, projectId, query, false, false, limit, offset);
    }

    @Override
    public List<ThreadMetaRecord> listByUserFiltered(
            String userId,
            String projectId,
            String query,
            boolean includeArchived,
            boolean archivedOnly,
            int limit,
            int offset) {
        int safeLimit = Math.max(1, Math.min(limit, 200));
        int safeOffset = Math.max(0, offset);
        StringBuilder sql = new StringBuilder("SELECT * FROM threads_meta WHERE user_id = ? AND deleted_at IS NULL");
        List<Object> params = new ArrayList<>();
        params.add(userId);
        if (projectId != null && !projectId.isBlank()) {
            sql.append(" AND project_id = ?");
            params.add(projectId.trim());
        }
        if (query != null && !query.isBlank()) {
            String escaped = escapeLike(query.trim().toLowerCase(Locale.ROOT));
            String pattern = "%" + escaped + "%";
            sql.append(
                    " AND (LOWER(title) LIKE ? ESCAPE '\\' OR LOWER(metadata_json) LIKE ? ESCAPE '\\' OR LOWER(thread_id) LIKE ? ESCAPE '\\')");
            params.add(pattern);
            params.add(pattern);
            params.add(pattern);
        }
        sql.append(" ORDER BY updated_at DESC");
        List<ThreadMetaRecord> candidates = jdbcTemplate.query(sql.toString(), ROW_MAPPER, params.toArray());
        return candidates.stream()
                .filter(record -> ThreadMetaJsonHelper.matchesArchiveFilter(record, includeArchived, archivedOnly))
                .sorted(ThreadMetaJsonHelper.PINNED_THEN_UPDATED_DESC)
                .skip(safeOffset)
                .limit(safeLimit)
                .toList();
    }

    @Override
    public int updateProjectId(String threadId, String userId, String projectId) {
        return jdbcTemplate.update(
                """
                UPDATE threads_meta
                SET project_id = ?, updated_at = ?
                WHERE thread_id = ? AND user_id = ? AND deleted_at IS NULL
                """,
                projectId,
                Timestamp.from(Instant.now()),
                threadId,
                userId);
    }

    @Override
    public int updateMetadata(
            String threadId, String userId, String title, String agentName, String projectId, String metadataJson) {
        return jdbcTemplate.update(
                """
                UPDATE threads_meta
                SET title = ?, agent_name = ?, project_id = ?, metadata_json = ?, updated_at = ?
                WHERE thread_id = ? AND user_id = ? AND deleted_at IS NULL
                """,
                title == null ? "" : title,
                agentName == null || agentName.isBlank() ? "general-assistant" : agentName,
                projectId,
                metadataJson == null || metadataJson.isBlank() ? "{}" : metadataJson,
                Timestamp.from(Instant.now()),
                threadId,
                userId);
    }

    @Override
    public int updateGoalState(String threadId, String userId, String goalStateJson) {
        return jdbcTemplate.update(
                """
                UPDATE threads_meta
                SET goal_state_json = ?, updated_at = ?
                WHERE thread_id = ? AND user_id = ? AND deleted_at IS NULL
                """,
                goalStateJson == null || goalStateJson.isBlank() ? "{}" : goalStateJson,
                Timestamp.from(Instant.now()),
                threadId,
                userId);
    }

    @Override
    public int updateStatus(String threadId, String status) {
        return jdbcTemplate.update(
                "UPDATE threads_meta SET status = ?, updated_at = ? WHERE thread_id = ?",
                status,
                Timestamp.from(Instant.now()),
                threadId);
    }

    @Override
    public int incrementMessageSeq(String threadId, long delta) {
        return jdbcTemplate.update(
                "UPDATE threads_meta SET message_seq = message_seq + ?, updated_at = ? WHERE thread_id = ?",
                delta,
                Timestamp.from(Instant.now()),
                threadId);
    }

    @Override
    public int updateTitle(String threadId, String userId, String title) {
        return jdbcTemplate.update(
                """
                UPDATE threads_meta
                SET title = ?, updated_at = ?
                WHERE thread_id = ? AND user_id = ? AND deleted_at IS NULL
                """,
                title == null ? "" : title,
                Timestamp.from(Instant.now()),
                threadId,
                userId);
    }

    @Override
    public int softDelete(String threadId, String userId) {
        Instant now = Instant.now();
        return jdbcTemplate.update(
                """
                UPDATE threads_meta
                SET deleted_at = ?, updated_at = ?
                WHERE thread_id = ? AND user_id = ? AND deleted_at IS NULL
                """,
                Timestamp.from(now),
                Timestamp.from(now),
                threadId,
                userId);
    }

    private static ThreadMetaRecord mapRow(ResultSet rs, int rowNum) throws SQLException {
        return new ThreadMetaRecord(
                rs.getString("thread_id"),
                rs.getString("user_id"),
                rs.getString("project_id"),
                rs.getString("title"),
                rs.getString("agent_name"),
                rs.getString("status"),
                rs.getLong("message_seq"),
                rs.getString("goal_state_json"),
                rs.getString("metadata_json"),
                toInstant(rs.getTimestamp("deleted_at")),
                toInstant(rs.getTimestamp("created_at")),
                toInstant(rs.getTimestamp("updated_at")));
    }

    private static Timestamp toTimestamp(Instant instant) {
        return instant == null ? null : Timestamp.from(instant);
    }

    private static Instant toInstant(Timestamp ts) {
        return ts == null ? null : ts.toInstant();
    }

    private static String escapeLike(String value) {
        return value.replace("\\", "\\\\").replace("%", "\\%").replace("_", "\\_");
    }
}
