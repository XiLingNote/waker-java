package com.waker.storage.approval;

import java.time.Instant;
import java.util.List;
import java.util.Optional;

/**
 * Repository contract for high-risk tool HITL approval requests ({@code tool_approval_requests}).
 */
public interface ToolApprovalRepository {

    void create(ToolApprovalRecord record);

    Optional<ToolApprovalRecord> findById(String id);

    List<ToolApprovalRecord> listBySession(String sessionId);

    List<ToolApprovalRecord> listPendingByUser(String userId);

    List<ToolApprovalRecord> listExpiredPending(Instant now);

    int decide(
            String id,
            String expectedStatus,
            String newStatus,
            String decidedBy,
            String decisionNote,
            Instant decidedAt);

    int revokeApprovedBySession(
            String sessionId, String userId, String revokedBy, String reason, Instant revokedAt);

    int markExpired(Instant now);
}
