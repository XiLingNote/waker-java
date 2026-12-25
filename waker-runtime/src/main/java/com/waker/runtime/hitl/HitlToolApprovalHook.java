package com.waker.runtime.hitl;

import com.fasterxml.jackson.core.type.TypeReference;
import com.waker.common.json.JsonUtils;
import com.waker.common.trace.TraceContext;
import com.waker.runtime.agent.WakerSessionContextHook;
import com.waker.runtime.employee.DigitalEmployeeProfile;
import com.waker.runtime.employee.DigitalEmployeeRegistry;
import com.waker.storage.approval.ToolApprovalRecord;
import com.waker.storage.approval.ToolApprovalRepository;
import com.waker.storage.employee.DigitalEmployeeRecord;
import com.waker.storage.employee.DigitalEmployeeRepository;
import io.agentscope.core.agent.Agent;
import io.agentscope.core.agent.AgentBase;
import io.agentscope.core.agent.RuntimeContext;
import io.agentscope.core.hook.Hook;
import io.agentscope.core.hook.HookEvent;
import io.agentscope.core.hook.PostReasoningEvent;
import io.agentscope.core.message.Msg;
import io.agentscope.core.message.MsgRole;
import io.agentscope.core.message.ToolResultBlock;
import io.agentscope.core.message.ToolUseBlock;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import reactor.core.publisher.Mono;
import reactor.util.context.ContextView;

/**
 * AgentScope {@link Hook} intercepting {@link PostReasoningEvent} to gate high-risk tool invocations
 * behind persistent {@link ToolApprovalRepository} HITL approval requests.
 *
 * <p>When HITL is neither active in {@link HitlApprovalContext} nor configured on the employee's
 * {@code interrupt_on} list, this hook is a zero-interference no-op.
 */
public final class HitlToolApprovalHook implements Hook {

    private static final Logger log = LoggerFactory.getLogger(HitlToolApprovalHook.class);
    private static final TypeReference<List<String>> STRING_LIST_TYPE = new TypeReference<>() {};
    private static final TypeReference<Map<String, Object>> MAP_TYPE = new TypeReference<>() {};
    private static final Duration DEFAULT_APPROVAL_TTL = Duration.ofHours(1);

    private final ToolApprovalRepository approvalRepository;
    private final ToolApprovalPolicy policy;
    private final DigitalEmployeeRepository employeeRepository;
    private final DigitalEmployeeRegistry employeeRegistry;
    private final Duration approvalTtl;

    public HitlToolApprovalHook(ToolApprovalRepository approvalRepository, ToolApprovalPolicy policy) {
        this(approvalRepository, policy, null, null, DEFAULT_APPROVAL_TTL);
    }

    public HitlToolApprovalHook(
            ToolApprovalRepository approvalRepository,
            ToolApprovalPolicy policy,
            DigitalEmployeeRepository employeeRepository,
            Duration approvalTtl) {
        this(approvalRepository, policy, employeeRepository, null, approvalTtl);
    }

    public HitlToolApprovalHook(
            ToolApprovalRepository approvalRepository,
            ToolApprovalPolicy policy,
            DigitalEmployeeRepository employeeRepository,
            DigitalEmployeeRegistry employeeRegistry,
            Duration approvalTtl) {
        this.approvalRepository = Objects.requireNonNull(approvalRepository, "approvalRepository must not be null");
        this.policy = Objects.requireNonNull(policy, "policy must not be null");
        this.employeeRepository = employeeRepository;
        this.employeeRegistry = employeeRegistry;
        this.approvalTtl = (approvalTtl == null || approvalTtl.isNegative() || approvalTtl.isZero())
                ? DEFAULT_APPROVAL_TTL
                : approvalTtl;
    }

    @Override
    public int priority() {
        return 10;
    }

    @Override
    public <T extends HookEvent> Mono<T> onEvent(T event) {
        return onEventForEmployee(event, null);
    }

    /**
     * Returns an employee-scoped {@link Hook} wrapper so {@link PostReasoningEvent} always knows the exact
     * {@code employeeId} even when {@code ReActAgent#getAgentId()} is an internal UUID.
     */
    public Hook boundToEmployee(String employeeId) {
        String boundId = hasText(employeeId) ? employeeId.trim() : null;
        return new Hook() {
            @Override
            public int priority() {
                return HitlToolApprovalHook.this.priority();
            }

            @Override
            public <T extends HookEvent> Mono<T> onEvent(T event) {
                return onEventForEmployee(event, boundId);
            }
        };
    }

    private <T extends HookEvent> Mono<T> onEventForEmployee(T event, String boundEmployeeId) {
        if (!(event instanceof PostReasoningEvent postReasoning)) {
            return Mono.just(event);
        }
        return Mono.deferContextual(ctxView -> {
            handlePostReasoning(postReasoning, ctxView, boundEmployeeId);
            return Mono.just(event);
        });
    }

    private void handlePostReasoning(PostReasoningEvent event, ContextView ctxView, String boundEmployeeId) {
        Msg reasoningMsg = event.getReasoningMessage();
        if (reasoningMsg == null) {
            return;
        }
        List<ToolUseBlock> toolCalls = reasoningMsg.getContentBlocks(ToolUseBlock.class);
        if (toolCalls.isEmpty()) {
            return;
        }

        HitlApprovalContext hitlCtx = HitlApprovalContext.resolve(ctxView);
        String employeeId = resolveEmployeeId(hitlCtx, boundEmployeeId, event.getAgent());
        Set<String> employeeInterruptOn = loadEmployeeInterruptOn(employeeId);

        Set<String> effectiveInterruptOn = new LinkedHashSet<>(employeeInterruptOn);
        if (hitlCtx != null && !hitlCtx.interruptOnTools().isEmpty()) {
            effectiveInterruptOn.addAll(hitlCtx.interruptOnTools());
        }

        RuntimeContext runtimeContext = extractRuntimeContext(ctxView);
        ToolApprovalPolicy.ApprovalMode approvalMode = resolveApprovalMode(runtimeContext);

        boolean hitlEnabled = hitlCtx != null && hitlCtx.hitlEnabled();
        boolean hasShellToolCall = toolCalls.stream()
                .map(ToolUseBlock::getName)
                .filter(Objects::nonNull)
                .anyMatch(ToolApprovalPolicy::isShellToolName);
        if (approvalMode == null && !hitlEnabled && effectiveInterruptOn.isEmpty() && !hasShellToolCall) {
            // Backward compatibility: leave non-HITL, non-shell invocations without explicit approvalMode untouched
            return;
        }
        ToolApprovalPolicy.ApprovalMode effectiveApprovalMode =
                (approvalMode == null && !hitlEnabled && effectiveInterruptOn.isEmpty() && hasShellToolCall)
                        ? ToolApprovalPolicy.ApprovalMode.AUTO
                        : approvalMode;

        String sessionId = resolveSessionId(hitlCtx, runtimeContext);
        String runId = resolveRunId(hitlCtx);
        String userId = resolveUserId(hitlCtx, runtimeContext);

        List<ToolApprovalRecord> existingSessionApprovals = approvalRepository.listBySession(sessionId);
        Instant now = Instant.now();

        boolean requiresHumanApproval = false;
        List<Msg> autoDeniedToolMsgs = new ArrayList<>();

        for (ToolUseBlock toolCall : toolCalls) {
            String toolCallId = hasText(toolCall.getId())
                    ? toolCall.getId()
                    : "tc-" + UUID.randomUUID().toString().substring(0, 8);
            Map<String, Object> args = toolCall.getInput() == null ? Map.of() : toolCall.getInput();
            String currentFingerprint = ToolApprovalPolicy.computeFingerprint(employeeId, toolCall.getName(), args);
            if (isAlreadyApproved(
                    hitlCtx,
                    existingSessionApprovals,
                    employeeId,
                    toolCallId,
                    toolCall.getName(),
                    currentFingerprint)) {
                continue;
            }

            ToolApprovalPolicy.Evaluation evaluation = policy.evaluate(
                    employeeId, toolCall.getName(), args, effectiveInterruptOn, hitlEnabled, effectiveApprovalMode);

            if (evaluation.action() == ToolApprovalPolicy.DecisionAction.ALLOW) {
                continue;
            }

            if (evaluation.action() == ToolApprovalPolicy.DecisionAction.DENY) {
                if (hitlCtx != null) {
                    hitlCtx.addDeniedReason(evaluation.reason());
                }
                ToolResultBlock deniedBlock = ToolResultBlock.error(
                                "Tool execution blocked by security policy: " + evaluation.reason())
                        .withIdAndName(toolCallId, toolCall.getName());
                autoDeniedToolMsgs.add(Msg.builder()
                        .name("tool")
                        .role(MsgRole.TOOL)
                        .content(deniedBlock)
                        .build());
                continue;
            }

            ToolApprovalRecord pendingRecord = findActivePending(
                            existingSessionApprovals, employeeId, toolCallId, currentFingerprint, now)
                    .orElseGet(() -> createPendingRecord(
                            sessionId,
                            runId,
                            employeeId,
                            userId,
                            toolCallId,
                            toolCall.getName(),
                            args,
                            evaluation,
                            now));

            if (hitlCtx != null) {
                hitlCtx.addPendingApproval(pendingRecord);
            }
            requiresHumanApproval = true;
            log.info(
                    "HITL intercepted tool execution: approvalId={}, sessionId={}, employeeId={}, tool={}, risk={}",
                    pendingRecord.id(),
                    sessionId,
                    employeeId,
                    toolCall.getName(),
                    evaluation.riskLevel());
        }

        if (requiresHumanApproval) {
            event.stopAgent();
        } else if (!autoDeniedToolMsgs.isEmpty() && autoDeniedToolMsgs.size() == toolCalls.size()) {
            event.gotoReasoning(autoDeniedToolMsgs);
        } else if (!autoDeniedToolMsgs.isEmpty()) {
            event.stopAgent();
        }
    }

    private ToolApprovalRecord createPendingRecord(
            String sessionId,
            String runId,
            String employeeId,
            String userId,
            String toolCallId,
            String toolName,
            Map<String, Object> args,
            ToolApprovalPolicy.Evaluation evaluation,
            Instant now) {
        String approvalId =
                "apr_" + UUID.randomUUID().toString().replace("-", "").substring(0, 16);
        ToolApprovalRecord record = new ToolApprovalRecord(
                approvalId,
                truncate(sessionId, 128),
                truncate(runId, 64),
                truncate(employeeId, 64),
                truncate(userId, 64),
                // Never truncate: Gemini/LiteLLM encode thought signatures into tool_call_id
                // (often 250+ chars). Resuming requires an exact match with AgentStateStore.
                toolCallId,
                truncate(toolName, 128),
                JsonUtils.toJson(args),
                evaluation.riskLevel(),
                "pending",
                null,
                "",
                now.plus(approvalTtl),
                null,
                now,
                now);
        approvalRepository.create(record);
        return record;
    }

    private static Optional<ToolApprovalRecord> findActivePending(
            List<ToolApprovalRecord> existing,
            String employeeId,
            String toolCallId,
            String currentFingerprint,
            Instant now) {
        for (ToolApprovalRecord record : existing) {
            if (Objects.equals(toolCallId, record.toolCallId())
                    && record.isPending()
                    && (record.expiresAt() == null || record.expiresAt().isAfter(now))
                    && matchesRecordFingerprint(record, employeeId, currentFingerprint)) {
                return Optional.of(record);
            }
        }
        return Optional.empty();
    }

    private static boolean isAlreadyApproved(
            HitlApprovalContext hitlCtx,
            List<ToolApprovalRecord> existing,
            String employeeId,
            String toolCallId,
            String toolName,
            String currentFingerprint) {
        boolean foundAnyRecordForId = false;
        for (ToolApprovalRecord record : existing) {
            if (Objects.equals(toolCallId, record.toolCallId()) && "approved".equalsIgnoreCase(record.status())) {
                foundAnyRecordForId = true;
                if (matchesRecordFingerprint(record, employeeId, currentFingerprint)) {
                    return true;
                }
                log.warn(
                        "Rejected HITL replay with modified tool/arguments for toolCallId={}, approvedTool={}, attemptedTool={}",
                        toolCallId,
                        record.toolName(),
                        toolName);
            }
        }
        if (foundAnyRecordForId) {
            return false;
        }
        return hitlCtx != null && hitlCtx.isApprovedToolCall(toolCallId, currentFingerprint);
    }

    private static boolean matchesRecordFingerprint(
            ToolApprovalRecord record, String employeeId, String currentFingerprint) {
        String effectiveEmp = hasText(record.employeeId()) ? record.employeeId() : employeeId;
        Map<String, Object> recordArgs = parseArgsMap(record.toolArgsJson());
        String recordFp = ToolApprovalPolicy.computeFingerprint(effectiveEmp, record.toolName(), recordArgs);
        return Objects.equals(recordFp, currentFingerprint);
    }

    private static Map<String, Object> parseArgsMap(String rawJson) {
        if (!hasText(rawJson)) {
            return Map.of();
        }
        try {
            Map<String, Object> parsed = JsonUtils.fromJson(rawJson, MAP_TYPE);
            return parsed == null ? Map.of() : parsed;
        } catch (Exception ex) {
            return Map.of();
        }
    }

    private Set<String> loadEmployeeInterruptOn(String employeeId) {
        if (!hasText(employeeId)) {
            return Set.of();
        }
        Set<String> result = new LinkedHashSet<>();
        if (employeeRepository != null) {
            try {
                Optional<DigitalEmployeeRecord> recordOpt = employeeRepository.findById(employeeId);
                if (recordOpt.isPresent()) {
                    String json = recordOpt.get().interruptOnJson();
                    if (hasText(json) && !"[]".equals(json.trim())) {
                        List<String> parsed = JsonUtils.fromJson(json, STRING_LIST_TYPE);
                        if (parsed != null) {
                            for (String item : parsed) {
                                if (hasText(item)) {
                                    result.add(item.trim());
                                }
                            }
                        }
                    }
                }
            } catch (Exception ex) {
                log.warn("Failed to parse interrupt_on_json for employeeId={}: {}", employeeId, ex.getMessage());
            }
        }
        if (result.isEmpty() && employeeRegistry != null) {
            Optional<DigitalEmployeeProfile> profileOpt = employeeRegistry.findById(employeeId);
            if (profileOpt.isPresent() && profileOpt.get().interruptOn() != null) {
                for (String item : profileOpt.get().interruptOn()) {
                    if (hasText(item)) {
                        result.add(item.trim());
                    }
                }
            }
        }
        return result;
    }

    private static ToolApprovalPolicy.ApprovalMode resolveApprovalMode(RuntimeContext runtimeContext) {
        if (runtimeContext == null) {
            return null;
        }
        Object raw = runtimeContext.get(WakerSessionContextHook.CTX_KEY_APPROVAL_MODE);
        if (raw == null) {
            raw = runtimeContext.get("approval_mode");
        }
        if (raw == null) {
            raw = runtimeContext.get("tool_approval_mode");
        }
        return ToolApprovalPolicy.ApprovalMode.parse(raw);
    }

    private static RuntimeContext extractRuntimeContext(ContextView ctxView) {
        if (ctxView != null && ctxView.hasKey(AgentBase.RUNTIME_CONTEXT_KEY)) {
            Object val = ctxView.get(AgentBase.RUNTIME_CONTEXT_KEY);
            if (val instanceof RuntimeContext rc) {
                return rc;
            }
        }
        return null;
    }

    private static String resolveEmployeeId(HitlApprovalContext hitlCtx, String boundEmployeeId, Agent agent) {
        if (hitlCtx != null && hasText(hitlCtx.employeeId())) {
            return hitlCtx.employeeId();
        }
        if (hasText(boundEmployeeId)) {
            return boundEmployeeId;
        }
        if (agent != null && hasText(agent.getAgentId())) {
            return agent.getAgentId();
        }
        return "general-assistant";
    }

    private static String resolveSessionId(HitlApprovalContext hitlCtx, RuntimeContext runtimeContext) {
        if (hitlCtx != null && hasText(hitlCtx.sessionId())) {
            return hitlCtx.sessionId();
        }
        if (runtimeContext != null && hasText(runtimeContext.getSessionId())) {
            return runtimeContext.getSessionId();
        }
        return "ses-" + UUID.randomUUID().toString().replace("-", "").substring(0, 12);
    }

    private static String resolveRunId(HitlApprovalContext hitlCtx) {
        if (hitlCtx != null && hasText(hitlCtx.runId())) {
            return hitlCtx.runId();
        }
        return "run-" + UUID.randomUUID().toString().replace("-", "").substring(0, 12);
    }

    private static String resolveUserId(HitlApprovalContext hitlCtx, RuntimeContext runtimeContext) {
        if (hitlCtx != null && hasText(hitlCtx.userId())) {
            return hitlCtx.userId();
        }
        if (runtimeContext != null && hasText(runtimeContext.getUserId())) {
            return runtimeContext.getUserId();
        }
        String traceUserId = TraceContext.current().userId();
        if (hasText(traceUserId)) {
            return traceUserId.trim();
        }
        return "system";
    }

    private static boolean hasText(String s) {
        return s != null && !s.isBlank();
    }

    private static String truncate(String s, int maxLen) {
        if (s == null) {
            return "";
        }
        return s.length() <= maxLen ? s : s.substring(0, maxLen);
    }
}
