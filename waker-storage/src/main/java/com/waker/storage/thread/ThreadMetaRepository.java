package com.waker.storage.thread;

import java.util.List;
import java.util.Optional;

/**
 * Repository contract for conversation thread metadata ({@code threads_meta}).
 */
public interface ThreadMetaRepository {

    void create(ThreadMetaRecord thread);

    Optional<ThreadMetaRecord> findById(String threadId);

    Optional<ThreadMetaRecord> findByIdAndUser(String threadId, String userId);

    List<ThreadMetaRecord> listByUser(String userId, int limit, int offset);

    List<ThreadMetaRecord> listByProjectAndUser(String projectId, String userId, int limit, int offset);

    List<ThreadMetaRecord> listByUserFiltered(String userId, String projectId, String query, int limit, int offset);

    default List<ThreadMetaRecord> listByUserFiltered(
            String userId,
            String projectId,
            String query,
            boolean includeArchived,
            boolean archivedOnly,
            int limit,
            int offset) {
        return listByUserFiltered(userId, projectId, query, limit, offset);
    }

    int updateProjectId(String threadId, String userId, String projectId);

    int updateMetadata(
            String threadId, String userId, String title, String agentName, String projectId, String metadataJson);

    int updateGoalState(String threadId, String userId, String goalStateJson);

    int updateStatus(String threadId, String status);

    int incrementMessageSeq(String threadId, long delta);

    int updateTitle(String threadId, String userId, String title);

    int softDelete(String threadId, String userId);
}
