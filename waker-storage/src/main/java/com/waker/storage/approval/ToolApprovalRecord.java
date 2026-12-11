package com.waker.storage.approval;

import java.time.Instant;

/**
 * Persistent high-risk tool HITL approval request row from {@code tool_approval_requests}.
 */
public record ToolApprovalRecord(
        String id,
        String sessionId,
        String runId,
        String employeeId,
        String userId,
        String toolCallId,
        String toolName,
        String toolArgsJson,
        String riskLevel,
        String status,
        String decidedBy,
        String decisionNote,
        Instant expiresAt,
        Instant decidedAt,
        Instant createdAt,
        Instant updatedAt) {

    public boolean isPending() {
        return "pending".equalsIgnoreCase(status);
    }
}
