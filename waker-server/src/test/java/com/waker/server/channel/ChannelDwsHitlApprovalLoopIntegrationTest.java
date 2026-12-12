package com.waker.server.channel;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.waker.common.error.ErrorCode;
import com.waker.common.error.WakerException;
import com.waker.runtime.employee.DigitalEmployeeProfile;
import com.waker.runtime.employee.InMemoryDigitalEmployeeRegistry;
import com.waker.server.channel.bus.ChannelAttachment;
import com.waker.server.channel.bus.ChannelMessageBus;
import com.waker.server.channel.bus.InboundMessage;
import com.waker.server.channel.bus.InboundMessageType;
import com.waker.server.channel.bus.OutboundMessage;
import com.waker.server.channel.policy.ChannelAgentBridge;
import com.waker.server.channel.policy.ChannelCommands;
import com.waker.server.channel.policy.ChannelDedupeStore;
import com.waker.server.channel.policy.EmployeeMentionResolver;
import com.waker.server.channel.policy.ProactiveSessionTracker;
import com.waker.server.channel.policy.WakerChannelRunPolicy;
import com.waker.storage.approval.InMemoryToolApprovalRepository;
import com.waker.storage.approval.ToolApprovalRecord;
import com.waker.storage.channel.InMemoryChannelConnectCodeRepository;
import com.waker.storage.channel.InMemoryChannelConnectionRepository;
import com.waker.storage.channel.InMemoryChannelThreadBindingRepository;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.CopyOnWriteArrayList;
import org.junit.jupiter.api.Test;

class ChannelDwsHitlApprovalLoopIntegrationTest {

    @Test
    void shouldCompleteDingTalkHitlApprovalAndRejectFlowEndToEnd() {
        InMemoryDigitalEmployeeRegistry employeeRegistry = new InMemoryDigitalEmployeeRegistry();
        InMemoryChannelConnectCodeRepository codeRepo = new InMemoryChannelConnectCodeRepository();
        InMemoryChannelConnectionRepository connRepo = new InMemoryChannelConnectionRepository();
        InMemoryChannelThreadBindingRepository bindingRepo = new InMemoryChannelThreadBindingRepository();
        InMemoryToolApprovalRepository approvalRepo = new InMemoryToolApprovalRepository();

        connRepo.upsertConnected("u-alice", "dingtalk", "dt-alice", "Alice", "corp-1", "DemoCorp", "[]", "{}");
        connRepo.upsertConnected("u-bob", "dingtalk", "dt-bob", "Bob", "corp-1", "DemoCorp", "[]", "{}");

        DigitalEmployeeProfile defaultEmp =
                employeeRegistry.findById(employeeRegistry.defaultEmployeeId()).orElseThrow();

        ChannelAgentBridge stubBridge = new ChannelAgentBridge() {
            @Override
            public String createThread(String userId, String title, String employeeId, Map<String, Object> metadata) {
                return "th-" + UUID.randomUUID().toString().substring(0, 8);
            }

            @Override
            public AgentTurnResult executeTurn(
                    String userId,
                    String employeeId,
                    String sessionId,
                    String threadId,
                    String prompt,
                    List<ChannelAttachment> attachments) {
                Instant now = Instant.now();
                String aprId =
                        "apr_" + UUID.randomUUID().toString().replace("-", "").substring(0, 12);
                ToolApprovalRecord rec = new ToolApprovalRecord(
                        aprId,
                        sessionId,
                        "run-1",
                        employeeId,
                        userId,
                        "tc-1",
                        "bash",
                        "{\"command\":\"dws mail send --to team@example.com --subject Weekly --body Done\"}",
                        "high",
                        "pending",
                        null,
                        "",
                        now.plusSeconds(3600),
                        null,
                        now,
                        now);
                approvalRepo.create(rec);
                return new AgentTurnResult("准备发送周报邮件，请确认执行。", defaultEmp, List.of(), List.of(rec));
            }

            @Override
            public String defaultEmployeeId() {
                return employeeRegistry.defaultEmployeeId();
            }

            @Override
            public Optional<DigitalEmployeeProfile> findEmployee(String employeeId) {
                return employeeRegistry.findById(employeeId);
            }

            @Override
            public List<DigitalEmployeeProfile> listEnabledEmployees() {
                return employeeRegistry.findEnabled();
            }

            @Override
            public List<String> listAvailableModels() {
                return List.of("gpt-4o-mini");
            }

            @Override
            public List<ToolApprovalRecord> listPendingApprovals(String userId) {
                return approvalRepo.listPendingByUser(userId);
            }

            @Override
            public Optional<ApprovalDecisionOutcome> decideApproval(
                    String userId, String approvalId, boolean approve, String note) {
                ToolApprovalRecord target;
                if (approvalId == null || approvalId.isBlank()) {
                    List<ToolApprovalRecord> pending = approvalRepo.listPendingByUser(userId);
                    if (pending.isEmpty()) {
                        return Optional.empty();
                    }
                    target = pending.get(pending.size() - 1);
                } else {
                    target = approvalRepo.findById(approvalId).orElse(null);
                    if (target == null) {
                        return Optional.empty();
                    }
                    if (!Objects.equals(userId, target.userId())) {
                        throw new WakerException(
                                ErrorCode.FORBIDDEN, "Tool approval request belongs to another user: " + target.id());
                    }
                }
                String nextStatus = approve ? "approved" : "rejected";
                approvalRepo.decide(target.id(), "pending", nextStatus, userId, note, Instant.now());
                ToolApprovalRecord updated = approvalRepo.findById(target.id()).orElseThrow();
                String reply = approve ? "已通过 dws 成功发送周报邮件。" : "已取消邮件发送（原因：" + note + "）。";
                return Optional.of(new ApprovalDecisionOutcome(
                        approve ? "completed" : "rejected", defaultEmp, reply, List.of(), updated));
            }
        };

        List<OutboundMessage> outbound = new CopyOnWriteArrayList<>();
        try (ChannelMessageBus bus = new ChannelMessageBus()) {
            bus.subscribeOutbound(outbound::add);
            WakerChannelRunPolicy policy = new WakerChannelRunPolicy(
                    bus,
                    codeRepo,
                    connRepo,
                    bindingRepo,
                    null,
                    employeeRegistry,
                    stubBridge,
                    new ProactiveSessionTracker(),
                    new ChannelDedupeStore(),
                    EmployeeMentionResolver.DEFAULT_BOT_ALIASES);

            assertTrue(ChannelCommands.isKnownCommand("/approvals"));
            assertTrue(ChannelCommands.isKnownCommand("/approve"));
            assertTrue(ChannelCommands.isKnownCommand("/reject"));

            // 1. Alice triggers a dws write command via DingTalk
            policy.handleInbound(new InboundMessage(
                    "dingtalk",
                    "m-1",
                    "chat-1",
                    "dt-alice",
                    "Alice",
                    "帮我用钉钉邮件发周报给 team@example.com",
                    InboundMessageType.CHAT,
                    false,
                    null,
                    List.of(),
                    Map.of(),
                    Instant.now()));

            assertEquals(1, outbound.size());
            String promptReply = outbound.get(0).text();
            assertTrue(promptReply.contains("高危操作待您审批"));
            assertTrue(promptReply.contains("dws mail send"));
            assertTrue(promptReply.contains("/approve"));

            String pendingApprovalId =
                    approvalRepo.listPendingByUser("u-alice").get(0).id();

            // 2. Bob attempts to approve Alice's request -> must be forbidden
            policy.handleInbound(new InboundMessage(
                    "dingtalk",
                    "m-2",
                    "chat-2",
                    "dt-bob",
                    "Bob",
                    "/approve " + pendingApprovalId,
                    InboundMessageType.COMMAND,
                    false,
                    null,
                    List.of(),
                    Map.of(),
                    Instant.now()));
            assertTrue(outbound.get(1).text().contains("审批处理失败"));
            assertEquals(1, approvalRepo.listPendingByUser("u-alice").size());

            // 3. Alice lists pending approvals via /approvals
            policy.handleInbound(new InboundMessage(
                    "dingtalk",
                    "m-3",
                    "chat-1",
                    "dt-alice",
                    "Alice",
                    "/approvals",
                    InboundMessageType.COMMAND,
                    false,
                    null,
                    List.of(),
                    Map.of(),
                    Instant.now()));
            assertTrue(outbound.get(2).text().contains(pendingApprovalId));

            // 4. Alice approves latest pending request via shorthand /approve
            policy.handleInbound(new InboundMessage(
                    "dingtalk",
                    "m-4",
                    "chat-1",
                    "dt-alice",
                    "Alice",
                    "/approve",
                    InboundMessageType.COMMAND,
                    false,
                    null,
                    List.of(),
                    Map.of(),
                    Instant.now()));
            assertTrue(outbound.get(3).text().contains("已批准并执行"));
            assertTrue(outbound.get(3).text().contains("成功发送周报邮件"));
            assertTrue(approvalRepo.listPendingByUser("u-alice").isEmpty());

            // 5. Alice triggers another write action and rejects it with a reason
            policy.handleInbound(new InboundMessage(
                    "dingtalk",
                    "m-5",
                    "chat-1",
                    "dt-alice",
                    "Alice",
                    "再发一封测试邮件",
                    InboundMessageType.CHAT,
                    false,
                    null,
                    List.of(),
                    Map.of(),
                    Instant.now()));
            policy.handleInbound(new InboundMessage(
                    "dingtalk",
                    "m-6",
                    "chat-1",
                    "dt-alice",
                    "Alice",
                    "/reject 收件人写错了",
                    InboundMessageType.COMMAND,
                    false,
                    null,
                    List.of(),
                    Map.of(),
                    Instant.now()));
            assertTrue(outbound.get(outbound.size() - 1).text().contains("已拒绝执行"));
            assertTrue(outbound.get(outbound.size() - 1).text().contains("收件人写错了"));
            assertTrue(approvalRepo.listPendingByUser("u-alice").isEmpty());
        }
    }
}
