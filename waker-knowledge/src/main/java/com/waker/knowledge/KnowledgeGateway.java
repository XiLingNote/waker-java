package com.waker.knowledge;

import java.util.List;

/**
 * Port for querying the 5-layer enterprise knowledge base and project memory.
 */
public interface KnowledgeGateway {

    record SearchHit(String sourceId, String title, String excerpt, double score) {}

    List<SearchHit> search(String projectId, String userId, String query, int topK);
}
