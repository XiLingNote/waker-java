package com.waker.storage.memory;

import java.time.Instant;
import java.util.List;
import java.util.Optional;

/**
 * Repository contract for DeerMem long-term memories ({@code memories}).
 */
public interface MemoryRepository {

    void create(MemoryRecord record);

    Optional<MemoryRecord> findById(String id);

    List<MemoryRecord> listGlobal(String userId, String agentName);

    List<MemoryRecord> listByProject(String userId, String projectId);

    List<MemoryRecord> listByUserAndScope(String userId, String scope);

    int updateFact(String id, String userId, String factText, double confidence, double correctionBoost);

    int touchAccessed(String id, Instant accessedAt);

    int deleteById(String id, String userId);

    int deleteByIds(List<String> ids);
}
