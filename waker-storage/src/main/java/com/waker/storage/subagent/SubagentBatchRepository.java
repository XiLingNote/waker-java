package com.waker.storage.subagent;

import java.time.Instant;
import java.util.List;
import java.util.Optional;

/**
 * Repository contract for {@code subagent_batches} and {@code subagent_batch_items}.
 */
public interface SubagentBatchRepository {

    void createBatch(SubagentBatchRecord batch);

    void createItem(SubagentBatchItemRecord item);

    Optional<SubagentBatchRecord> findBatch(String batchId);

    Optional<SubagentBatchRecord> findBatchByIdAndUser(String batchId, String userId);

    List<SubagentBatchRecord> listBatchesByThread(String threadId, String userId, int limit, int offset);

    int updateBatchStatus(
            String batchId, String status, String summaryText, String artifactsJson, String acceptanceJson);

    Optional<SubagentBatchItemRecord> findItem(String itemId);

    List<SubagentBatchItemRecord> listItems(String batchId);

    int acquireLease(String itemId, String leaseOwner, Instant expiresAt);

    int markItemCompleted(String itemId, String resultSummary, String sourcesJson, String artifactsJson);

    int markItemFailed(String itemId, String errorMessage);

    int markItemCancelled(String itemId, String reason);

    int resetItemForRetry(String itemId);
}
