package com.waker.server.channel.policy;

import com.waker.runtime.employee.DigitalEmployeeProfile;
import com.waker.server.channel.bus.ChannelAttachment;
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

    record AgentTurnResult(
            String replyText, DigitalEmployeeProfile employee, List<ChannelAttachment> outboundAttachments) {
        public AgentTurnResult {
            replyText = replyText == null ? "" : replyText;
            outboundAttachments = outboundAttachments == null ? List.of() : List.copyOf(outboundAttachments);
        }
    }
}
