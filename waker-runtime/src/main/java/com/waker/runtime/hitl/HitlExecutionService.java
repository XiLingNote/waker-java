package com.waker.runtime.hitl;

import com.fasterxml.jackson.core.type.TypeReference;
import com.waker.common.error.ErrorCode;
import com.waker.common.error.WakerException;
import com.waker.common.json.JsonUtils;
import com.waker.common.limiter.PriorityLlmLimiter;
import com.waker.runtime.agent.DigitalEmployeeAgentFactory;
import com.waker.runtime.agent.RunRecorder;
import com.waker.runtime.agent.RunUsageAccumulator;
import com.waker.runtime.agent.WakerSessionContextHook;
import com.waker.runtime.llm.LlmPriorityContext;
import com.waker.sandbox.SandboxExecutionContext;
import com.waker.storage.approval.ToolApprovalRecord;
import com.waker.storage.approval.ToolApprovalRepository;
import io.agentscope.core.agent.RuntimeContext;
import io.agentscope.core.message.GenerateReason;
import io.agentscope.core.message.Msg;
import io.agentscope.core.message.MsgRole;
import io.agentscope.core.message.ToolResultBlock;
import io.agentscope.core.message.ToolUseBlock;
import io.agentscope.core.tool.ToolCallParam;
import io.agentscope.harness.agent.HarnessAgent;
import java.time.Instant;
import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.locks.ReentrantLock;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * Orchestrates HITL-guarded agent execution and approval/rejection resumption against
 * {@link DigitalEmployeeAgentFactory}, {@link ToolApprovalRepository}, and AgentScope {@code AgentStateStore}.
 */
public class HitlExecutionService {

    private static final Logger log = LoggerFactory.getLogger(HitlExecutionService.class);
    private static final TypeReference<Map<String, Object>> MAP_TYPE = new TypeReference<>() {};

    private final DigitalEmployeeAgentFactory agentFactory;
    private final ToolApprovalRepository approvalRepository;
    private final RunRecorder runRecorder;
    private final ConcurrentHashMap<String, StagedRunState> stagedRuns = new ConcurrentHashMap<>();

    public HitlExecutionService(DigitalEmployeeAgentFactory agentFactory, ToolApprovalRepository approvalRepository) {
        this(agentFactory, approvalRepository, null);
    }

    public HitlExecutionService(
            DigitalEmployeeAgentFactory agentFactory,
            ToolApprovalRepository approvalRepository,
            RunRecorder runRecorder) {
        this.agentFactory = Objects.requireNonNull(agentFactory, "agentFactory must not be null");
        this.approvalRepository = Objects.requireNonNull(approvalRepository, "approvalRepository must not be null");
        this.runRecorder = runRecorder;
    }

    public HitlExecutionResult executeWithHitl(String employeeId, String sessionId, String userId, String prompt) {
        return executeWithHitl(employeeId, sessionId, userId, prompt, Set.of(), PriorityLlmLimiter.Priority.FOREGROUND);
    }

    public HitlExecutionResult executeWithHitl(
            String employeeId,
            String sessionId,
            String userId,
            String prompt,
            Set<String> interruptOnOverride,
            PriorityLlmLimiter.Priority priority) {
        if (prompt == null || prompt.isBlank()) {
            throw new WakerException(ErrorCode.INVALID_ARGUMENT, "prompt must not be blank");
        }
        String resolvedEmployeeId = hasText(employeeId) ? employeeId.trim() : "general-assistant";
        String resolvedSessionId = hasText(sessionId)
                ? sessionId.trim()
                : "ses-" + UUID.randomUUID().toString().replace("-", "").substring(0, 12);
        String resolvedUserId = hasText(userId) ? userId.trim() : "system";
        String runId = "run-" + UUID.randomUUID().toString().replace("-", "").substring(0, 12);
        PriorityLlmLimiter.Priority effectivePriority =
                priority == null ? PriorityLlmLimiter.Priority.FOREGROUND : priority;

        HitlApprovalContext hitlCtx = HitlApprovalContext.builder()
                .sessionId(resolvedSessionId)
                .runId(runId)
                .userId(resolvedUserId)
                .employeeId(resolvedEmployeeId)
                .hitlEnabled(true)
                .interruptOnTools(interruptOnOverride)
                .build();

        HarnessAgent agent = agentFactory.getOrCreateAgent(resolvedEmployeeId);
        Instant startedAt = Instant.now();
        RunUsageAccumulator usageAcc = new RunUsageAccumulator();
        RuntimeContext runtimeContext = RuntimeContext.builder()
                .sessionId(resolvedSessionId)
                .userId(resolvedUserId)
                .put(WakerSessionContextHook.CTX_KEY_RUN_ID, runId)
                .put(WakerSessionContextHook.CTX_KEY_RUN_USAGE_ACCUMULATOR, usageAcc)
                .build();

        Msg reply;
        try {
            reply = SandboxExecutionContext.withUser(
                    resolvedUserId,
                    () -> LlmPriorityContext.withPriority(
                            effectivePriority,
                            () -> HitlApprovalContext.withContext(hitlCtx, () -> agent.call(prompt, runtimeContext)
                                    .contextWrite(HitlApprovalContext.reactorContext(hitlCtx))
                                    .contextWrite(LlmPriorityContext.reactorContext(effectivePriority))
                                    .block())));
        } catch (RuntimeException ex) {
            recordFallbackRunIfNeeded(
                    usageAcc,
                    runId,
                    resolvedSessionId,
                    resolvedUserId,
                    resolvedEmployeeId,
                    "failed",
                    prompt,
                    null,
                    startedAt,
                    ex);
            throw ex;
        }

        List<ToolApprovalRecord> pending = hitlCtx.pendingApprovals();
        if (!pending.isEmpty()
                || (reply != null && reply.getGenerateReason() == GenerateReason.REASONING_STOP_REQUESTED)) {
            recordFallbackRunIfNeeded(
                    usageAcc,
                    runId,
                    resolvedSessionId,
                    resolvedUserId,
                    resolvedEmployeeId,
                    "interrupted",
                    prompt,
                    reply,
                    startedAt,
                    null);
            if (pending.isEmpty()) {
                pending = approvalRepository.listBySession(resolvedSessionId).stream()
                        .filter(r -> Objects.equals(runId, r.runId()) && r.isPending())
                        .toList();
            }
            if (interruptOnOverride != null && !interruptOnOverride.isEmpty()) {
                String runKey = resolvedSessionId + "::" + runId;
                StagedRunState staged = stagedRuns.computeIfAbsent(runKey, ignored -> new StagedRunState());
                staged.lock.lock();
                try {
                    staged.interruptOnOverride.addAll(interruptOnOverride);
                } finally {
                    staged.lock.unlock();
                }
            }
            return new HitlExecutionResult(
                    HitlExecutionResult.Status.APPROVAL_REQUIRED,
                    resolvedSessionId,
                    runId,
                    resolvedEmployeeId,
                    resolvedUserId,
                    reply == null ? "" : nullToEmpty(reply.getTextContent()),
                    pending,
                    null,
                    false);
        }

        recordFallbackRunIfNeeded(
                usageAcc,
                runId,
                resolvedSessionId,
                resolvedUserId,
                resolvedEmployeeId,
                "completed",
                prompt,
                reply,
                startedAt,
                null);
        return new HitlExecutionResult(
                HitlExecutionResult.Status.COMPLETED,
                resolvedSessionId,
                runId,
                resolvedEmployeeId,
                resolvedUserId,
                reply == null ? "" : nullToEmpty(reply.getTextContent()),
                List.of(),
                null,
                false);
    }

    public HitlExecutionResult approveAndResume(String approvalId, String reviewerUserId, String note) {
        return decideAndResume(approvalId, reviewerUserId, note, true, PriorityLlmLimiter.Priority.FOREGROUND);
    }

    public HitlExecutionResult rejectAndResume(String approvalId, String reviewerUserId, String note) {
        return decideAndResume(approvalId, reviewerUserId, note, false, PriorityLlmLimiter.Priority.FOREGROUND);
    }

    public int expirePending(Instant now) {
        return approvalRepository.markExpired(now == null ? Instant.now() : now);
    }

    public int revokeSessionGrants(String sessionId, String scopedUserId, String actorUserId) {
        if (!hasText(sessionId)) {
            throw new WakerException(ErrorCode.INVALID_ARGUMENT, "sessionId must not be blank");
        }
        String trimmedSessionId = sessionId.trim();
        String actor = hasText(actorUserId) ? actorUserId.trim() : "user";
        int revoked = approvalRepository.revokeApprovedBySession(
                trimmedSessionId, scopedUserId, actor, "Session approval grants revoked", Instant.now());
        String prefix = trimmedSessionId + "::";
        for (String runKey : List.copyOf(stagedRuns.keySet())) {
            if (runKey.startsWith(prefix)) {
                StagedRunState staged = stagedRuns.get(runKey);
                if (staged != null) {
                    staged.lock.lock();
                    try {
                        staged.approvedToolCallIds.clear();
                    } finally {
                        staged.lock.unlock();
                    }
                }
            }
        }
        return revoked;
    }

    private HitlExecutionResult decideAndResume(
            String approvalId,
            String reviewerUserId,
            String note,
            boolean approve,
            PriorityLlmLimiter.Priority priority) {
        if (!hasText(approvalId)) {
            throw new WakerException(ErrorCode.INVALID_ARGUMENT, "approvalId must not be blank");
        }
        String actor = hasText(reviewerUserId) ? reviewerUserId.trim() : "reviewer";
        ToolApprovalRecord existing = approvalRepository
                .findById(approvalId.trim())
                .orElseThrow(() ->
                        new WakerException(ErrorCode.NOT_FOUND, "Tool approval request not found: " + approvalId));

        Instant now = Instant.now();
        if (existing.isPending()
                && existing.expiresAt() != null
                && existing.expiresAt().isBefore(now)) {
            approvalRepository.decide(existing.id(), "pending", "expired", actor, "Approval request expired", now);
            throw new WakerException(ErrorCode.CONFLICT, "Approval request has expired: " + approvalId);
        }
        if (!existing.isPending()) {
            throw new WakerException(
                    ErrorCode.CONFLICT,
                    "Approval request is already in status '" + existing.status() + "': " + approvalId);
        }

        String targetStatus = approve ? "approved" : "rejected";
        int updated = approvalRepository.decide(
                existing.id(), "pending", targetStatus, actor, note == null ? "" : note.trim(), now);
        if (updated == 0) {
            throw new WakerException(
                    ErrorCode.CONFLICT,
                    "Concurrent modification detected: approval request already decided: " + approvalId);
        }

        ToolApprovalRecord decidedRecord = approvalRepository
                .findById(existing.id())
                .orElse(new ToolApprovalRecord(
                        existing.id(),
                        existing.sessionId(),
                        existing.runId(),
                        existing.employeeId(),
                        existing.userId(),
                        existing.toolCallId(),
                        existing.toolName(),
                        existing.toolArgsJson(),
                        existing.riskLevel(),
                        targetStatus,
                        actor,
                        note == null ? "" : note.trim(),
                        existing.expiresAt(),
                        now,
                        existing.createdAt(),
                        now));

        HarnessAgent agent = agentFactory.getOrCreateAgent(decidedRecord.employeeId());
        RuntimeContext runtimeContext = RuntimeContext.builder()
                .sessionId(decidedRecord.sessionId())
                .userId(decidedRecord.userId())
                .build();

        ToolResultBlock toolResultBlock = approve
                ? SandboxExecutionContext.withUser(
                        decidedRecord.userId(), () -> executeApprovedTool(agent, decidedRecord, runtimeContext))
                : buildRejectedToolResult(decidedRecord, note);

        Msg toolResultMsg = Msg.builder()
                .name("tool")
                .role(MsgRole.TOOL)
                .content(toolResultBlock)
                .build();

        String runKey = decidedRecord.sessionId() + "::" + decidedRecord.runId();
        StagedRunState staged = stagedRuns.computeIfAbsent(runKey, ignored -> new StagedRunState());
        List<Msg> messagesToResume;
        Set<String> approvedToolIds;
        Set<String> carriedInterruptOn;
        List<ToolApprovalRecord> remainingPending;

        staged.lock.lock();
        try {
            staged.toolResultMsgs.add(toolResultMsg);
            if (approve) {
                staged.approvedToolCallIds.add(decidedRecord.toolCallId());
            }
            remainingPending = approvalRepository.listBySession(decidedRecord.sessionId()).stream()
                    .filter(r -> Objects.equals(decidedRecord.runId(), r.runId()) && r.isPending())
                    .filter(r -> r.expiresAt() == null || !r.expiresAt().isBefore(now))
                    .toList();

            if (!remainingPending.isEmpty()) {
                return new HitlExecutionResult(
                        HitlExecutionResult.Status.APPROVAL_REQUIRED,
                        decidedRecord.sessionId(),
                        decidedRecord.runId(),
                        decidedRecord.employeeId(),
                        decidedRecord.userId(),
                        "",
                        remainingPending,
                        decidedRecord,
                        approve);
            }
            messagesToResume = List.copyOf(staged.toolResultMsgs);
            approvedToolIds = Set.copyOf(staged.approvedToolCallIds);
            carriedInterruptOn = Set.copyOf(staged.interruptOnOverride);
            stagedRuns.remove(runKey, staged);
        } finally {
            staged.lock.unlock();
        }

        String resumeRunId =
                "run-" + UUID.randomUUID().toString().replace("-", "").substring(0, 12);
        Instant resumeStartedAt = Instant.now();
        RunUsageAccumulator resumeAcc = new RunUsageAccumulator();
        RuntimeContext resumeRuntimeContext = RuntimeContext.builder()
                .sessionId(decidedRecord.sessionId())
                .userId(decidedRecord.userId())
                .put(WakerSessionContextHook.CTX_KEY_RUN_ID, resumeRunId)
                .put(WakerSessionContextHook.CTX_KEY_RUN_USAGE_ACCUMULATOR, resumeAcc)
                .build();
        HitlApprovalContext resumeCtx = HitlApprovalContext.builder()
                .sessionId(decidedRecord.sessionId())
                .runId(resumeRunId)
                .userId(decidedRecord.userId())
                .employeeId(decidedRecord.employeeId())
                .hitlEnabled(true)
                .interruptOnTools(carriedInterruptOn)
                .approvedToolCallIds(approvedToolIds)
                .build();

        PriorityLlmLimiter.Priority effectivePriority =
                priority == null ? PriorityLlmLimiter.Priority.FOREGROUND : priority;

        Msg reply;
        try {
            reply = SandboxExecutionContext.withUser(
                    decidedRecord.userId(),
                    () -> LlmPriorityContext.withPriority(
                            effectivePriority,
                            () -> HitlApprovalContext.withContext(
                                    resumeCtx, () -> agent.call(messagesToResume, resumeRuntimeContext)
                                            .contextWrite(HitlApprovalContext.reactorContext(resumeCtx))
                                            .contextWrite(LlmPriorityContext.reactorContext(effectivePriority))
                                            .block())));
        } catch (RuntimeException ex) {
            recordFallbackRunIfNeeded(
                    resumeAcc,
                    resumeRunId,
                    decidedRecord.sessionId(),
                    decidedRecord.userId(),
                    decidedRecord.employeeId(),
                    "failed",
                    null,
                    null,
                    resumeStartedAt,
                    ex);
            throw ex;
        }

        List<ToolApprovalRecord> newPending = resumeCtx.pendingApprovals();
        if (!newPending.isEmpty()
                || (reply != null && reply.getGenerateReason() == GenerateReason.REASONING_STOP_REQUESTED)) {
            recordFallbackRunIfNeeded(
                    resumeAcc,
                    resumeRunId,
                    decidedRecord.sessionId(),
                    decidedRecord.userId(),
                    decidedRecord.employeeId(),
                    "interrupted",
                    null,
                    reply,
                    resumeStartedAt,
                    null);
            if (!carriedInterruptOn.isEmpty()) {
                String nextRunKey = decidedRecord.sessionId() + "::" + resumeRunId;
                StagedRunState nextStaged = stagedRuns.computeIfAbsent(nextRunKey, ignored -> new StagedRunState());
                nextStaged.lock.lock();
                try {
                    nextStaged.interruptOnOverride.addAll(carriedInterruptOn);
                } finally {
                    nextStaged.lock.unlock();
                }
            }
            return new HitlExecutionResult(
                    HitlExecutionResult.Status.APPROVAL_REQUIRED,
                    decidedRecord.sessionId(),
                    resumeRunId,
                    decidedRecord.employeeId(),
                    decidedRecord.userId(),
                    reply == null ? "" : nullToEmpty(reply.getTextContent()),
                    newPending,
                    decidedRecord,
                    approve);
        }

        recordFallbackRunIfNeeded(
                resumeAcc,
                resumeRunId,
                decidedRecord.sessionId(),
                decidedRecord.userId(),
                decidedRecord.employeeId(),
                approve ? "completed" : "interrupted",
                null,
                reply,
                resumeStartedAt,
                null);
        HitlExecutionResult.Status finalStatus =
                approve ? HitlExecutionResult.Status.COMPLETED : HitlExecutionResult.Status.REJECTED;
        return new HitlExecutionResult(
                finalStatus,
                decidedRecord.sessionId(),
                decidedRecord.runId(),
                decidedRecord.employeeId(),
                decidedRecord.userId(),
                reply == null ? "" : nullToEmpty(reply.getTextContent()),
                List.of(),
                decidedRecord,
                approve);
    }

    private ToolResultBlock executeApprovedTool(
            HarnessAgent agent, ToolApprovalRecord record, RuntimeContext runtimeContext) {
        Map<String, Object> args = parseToolArgs(record.toolArgsJson());
        if (agent.getToolkit() == null || agent.getToolkit().getTool(record.toolName()) == null) {
            log.warn(
                    "Approved tool '{}' not registered in toolkit for employeeId={}",
                    record.toolName(),
                    record.employeeId());
            return ToolResultBlock.error("Tool '" + record.toolName() + "' is not available in employee toolkit")
                    .withIdAndName(record.toolCallId(), record.toolName());
        }

        ToolUseBlock toolUseBlock = ToolUseBlock.builder()
                .id(record.toolCallId())
                .name(record.toolName())
                .input(args)
                .build();
        ToolCallParam param = ToolCallParam.builder()
                .toolUseBlock(toolUseBlock)
                .input(args)
                .agent(agent)
                .runtimeContext(runtimeContext)
                .build();

        ToolResultBlock rawResult = agent.getToolkit().callTool(param).block();
        if (rawResult == null) {
            return ToolResultBlock.text("Tool executed with empty output")
                    .withIdAndName(record.toolCallId(), record.toolName());
        }
        return rawResult.withIdAndName(record.toolCallId(), record.toolName());
    }

    private static ToolResultBlock buildRejectedToolResult(ToolApprovalRecord record, String note) {
        String message = hasText(note)
                ? "Tool execution rejected by reviewer: " + note.trim()
                : "Tool execution rejected by reviewer";
        return ToolResultBlock.error(message).withIdAndName(record.toolCallId(), record.toolName());
    }

    private static Map<String, Object> parseToolArgs(String toolArgsJson) {
        if (!hasText(toolArgsJson)) {
            return Map.of();
        }
        try {
            Map<String, Object> parsed = JsonUtils.fromJson(toolArgsJson, MAP_TYPE);
            return parsed == null ? Map.of() : parsed;
        } catch (Exception ex) {
            return Map.of();
        }
    }

    private void recordFallbackRunIfNeeded(
            RunUsageAccumulator acc,
            String runId,
            String sessionId,
            String userId,
            String employeeId,
            String status,
            String prompt,
            Msg reply,
            Instant startedAt,
            Throwable error) {
        if (runRecorder == null || acc == null || !acc.markPersisted()) {
            return;
        }
        if (acc.llmCalls() == 0) {
            long estIn = RunUsageAccumulator.estimateTokensForText(prompt);
            long estOut = reply == null ? 0L : RunUsageAccumulator.estimateTokensForBlocks(reply.getContent());
            if (estIn > 0L || estOut > 0L) {
                acc.recordLlmCall(acc.lastModelName(), estIn, estOut, 0L, estIn + estOut, true);
            }
        }
        String errCode = error == null ? null : error.getClass().getSimpleName();
        String errMsg = error == null ? null : error.getMessage();
        try {
            runRecorder.recordRun(new RunRecorder.RecordedRun(
                    runId,
                    sessionId,
                    userId,
                    employeeId,
                    status,
                    acc.lastModelName(),
                    acc.inputTokens(),
                    acc.outputTokens(),
                    acc.cachedTokens(),
                    acc.totalTokens(),
                    acc.lastContextTokens(),
                    acc.llmCalls(),
                    acc.isEstimated(),
                    startedAt,
                    Instant.now(),
                    errCode,
                    errMsg));
        } catch (Exception ex) {
            log.warn("Failed to record HITL run {} for session {}: {}", runId, sessionId, ex.getMessage());
        }
    }

    private static boolean hasText(String s) {
        return s != null && !s.isBlank();
    }

    private static String nullToEmpty(String s) {
        return s == null ? "" : s;
    }

    private static final class StagedRunState {
        private final ReentrantLock lock = new ReentrantLock();
        private final List<Msg> toolResultMsgs = new ArrayList<>();
        private final Set<String> approvedToolCallIds = new LinkedHashSet<>();
        private final Set<String> interruptOnOverride = new LinkedHashSet<>();
    }
}
