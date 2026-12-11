package com.waker.storage.project;

import java.util.List;
import java.util.Optional;

/**
 * Repository contract for user-owned projects ({@code projects}).
 */
public interface ProjectRepository {

    void create(ProjectRecord project);

    Optional<ProjectRecord> findById(String id);

    Optional<ProjectRecord> findByIdAndUser(String id, String userId);

    List<ProjectRecord> listByUser(String userId, Boolean archivedFilter);

    int update(String id, String userId, String name, String description, String instructions, String metadataJson);

    int updateArchived(String id, String userId, boolean archived);

    int updateMemoryEnabled(String id, String userId, boolean memoryEnabled);

    int updateInstructions(String id, String userId, String instructions);

    int delete(String id, String userId);
}
