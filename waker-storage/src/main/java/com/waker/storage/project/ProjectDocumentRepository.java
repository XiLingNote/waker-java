package com.waker.storage.project;

import java.time.Instant;
import java.util.List;
import java.util.Optional;

/**
 * Repository contract for project documents ({@code project_documents}) with SHA-256 deduplication and trash lifecycle.
 */
public interface ProjectDocumentRepository {

    void create(ProjectDocumentRecord doc);

    Optional<ProjectDocumentRecord> findActiveByIdAndProject(String id, String projectId, String userId);

    Optional<ProjectDocumentRecord> findActiveByProjectAndSha256(String projectId, String userId, String sha256);

    List<ProjectDocumentRecord> listActiveByProject(String projectId, String userId, int limit, int offset);

    default List<ProjectDocumentRecord> listActiveByUser(String userId, int limit, int offset) {
        return List.of();
    }

    int countActiveByProject(String projectId, String userId);

    int updateSummary(String id, String summary);

    int moveToTrash(String id, String projectId, String userId, String originProjectName);

    Optional<ProjectDocumentRecord> findTrashedByIdAndUser(String id, String userId);

    List<ProjectDocumentRecord> listTrashedByUser(String userId, int limit, int offset);

    int countTrashedByUser(String userId);

    int restoreFromTrash(String id, String userId, String targetProjectId);

    List<ProjectDocumentRecord> listExpiredTrashed(String userId, Instant cutoff);

    int deleteHardByIdAndUser(String id, String userId);

    long countReferencesToStoredPath(String storedRelpath);
}
