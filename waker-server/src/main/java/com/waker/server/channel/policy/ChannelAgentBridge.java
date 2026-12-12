package com.waker.server.channel.policy;

import com.waker.runtime.employee.DigitalEmployeeProfile;
import com.waker.server.channel.bus.ChannelAttachment;
import com.waker.storage.approval.ToolApprovalRecord;
import java.util.List;
import java.util.Map;
import java.util.Optional;

/**
 * Bridge invoked by {@link WakerChannelRunPolicy} to create threads, resolve digital employees,
 * and execute multi-turn agent calls inside the Waker server.
 */
public interface ChannelAgentBridge {

    String createThread(String userId, String title, String employeeId, Map<String, Object> metadata);

    AgentTurnResult executeTurn(
            String userId,
            String employeeId,
            String sessionId,
            String threadId,
            String prompt,
            List<ChannelAttachment> attachments);

    String defaultEmployeeId();

    Optional<DigitalEmployeeProfile> findEmployee(String employeeId);

    List<DigitalEmployeeProfile> listEnabledEmployees();

    List<String> listAvailableModels();

    default List<ToolApprovalRecord> listPendingApprovals(String userId) {
        return List.of();
    }

    default Optional<ApprovalDecisionOutcome> decideApproval(
            String userId, String approvalId, boolean approve, String note) {
        return Optional.empty();
    }

    record AgentTurnResult(
            String replyText,
            DigitalEmployeeProfile employee,
            List<ChannelAttachment> outboundAttachments,
            List<ToolApprovalRecord> pendingApprovals) {

        public AgentTurnResult(
                String replyText, DigitalEmployeeProfile employee, List<ChannelAttachment> outboundAttachments) {
            this(replyText, employee, outboundAttachments, List.of());
        }

        public AgentTurnResult {
            replyText = replyText == null ? "" : replyText;
            outboundAttachments = outboundAttachments == null ? List.of() : List.copyOf(outboundAttachments);
            pendingApprovals = pendingApprovals == null ? List.of() : List.copyOf(pendingApprovals);
        }

        public boolean requiresApproval() {
            return !pendingApprovals.isEmpty();
        }
    }

    record ApprovalDecisionOutcome(
            String status,
            DigitalEmployeeProfile employee,
            String replyText,
            List<ToolApprovalRecord> pendingApprovals,
            ToolApprovalRecord decidedApproval) {

        public ApprovalDecisionOutcome {
            status = status == null ? "completed" : status;
            replyText = replyText == null ? "" : replyText;
            pendingApprovals = pendingApprovals == null ? List.of() : List.copyOf(pendingApprovals);
        }

        public boolean requiresApproval() {
            return !pendingApprovals.isEmpty();
        }
    }
}
