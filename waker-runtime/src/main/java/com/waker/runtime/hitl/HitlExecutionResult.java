package com.waker.runtime.hitl;

import com.waker.storage.approval.ToolApprovalRecord;
import java.util.List;

/**
 * Structured outcome of a HITL-protected agent execution, approval resume, or rejection resume.
 */
public record HitlExecutionResult(
        Status status,
        String sessionId,
        String runId,
        String employeeId,
        String userId,
        String replyText,
        List<ToolApprovalRecord> pendingApprovals,
        ToolApprovalRecord decidedApproval,
        boolean toolExecuted) {

    public enum Status {
        COMPLETED,
        APPROVAL_REQUIRED,
        REJECTED
    }

    public HitlExecutionResult {
        pendingApprovals = pendingApprovals == null ? List.of() : List.copyOf(pendingApprovals);
        replyText = replyText == null ? "" : replyText;
    }

    public boolean requiresApproval() {
        return status == Status.APPROVAL_REQUIRED;
    }
}
