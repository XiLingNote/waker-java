package com.waker.runtime.agent;

import com.waker.common.trace.TraceContext;
import io.agentscope.core.agent.AgentBase;
import io.agentscope.core.agent.RuntimeContext;
import io.agentscope.core.hook.ErrorEvent;
import io.agentscope.core.hook.Hook;
import io.agentscope.core.hook.HookEvent;
import io.agentscope.core.hook.PostActingEvent;
import io.agentscope.core.hook.PostCallEvent;
import io.agentscope.core.hook.PreCallEvent;
import io.agentscope.core.message.GenerateReason;
import io.agentscope.core.message.Msg;
import io.agentscope.core.message.ToolUseBlock;
import io.agentscope.core.model.ChatUsage;
import java.nio.file.Path;
import java.time.Instant;
import java.util.Collection;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import java.util.function.Function;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import reactor.core.publisher.Mono;
import reactor.util.context.ContextView;

/**
 * Per-invocation AgentScope {@link Hook} that:
 * <ol>
 *   <li>Injects project instructions/documents/memory ({@code <project_context>}) on {@link PreCallEvent} when
 *       {@code RuntimeContext} carries {@code projectId} and {@code userId};</li>
 *   <li>Synchronizes thread uploads/artifacts into the thread-scoped sandbox workspace before each call and copies
 *       generated sandbox outputs back into thread artifact storage on output-producing tool completion
 *       ({@link PostActingEvent}) and {@link PostCallEvent}.</li>
 * </ol>
 */
public final class WakerSessionContextHook implements Hook {

    private static final Logger log = LoggerFactory.getLogger(WakerSessionContextHook.class);
    public static final String CTX_KEY_MODE = "mode";
    public static final String CTX_KEY_MODEL_NAME = "modelName";
    public static final String CTX_KEY_REASONING_EFFORT = "reasoningEffort";
    public static final String CTX_KEY_APPROVAL_MODE = "approvalMode";
    public static final String CTX_KEY_THREAD_GOAL = "threadGoal";
    public static final String CTX_KEY_RUN_ID = "runId";
    public static final String CTX_KEY_KNOWLEDGE_SCOPE_MODE = "knowledgeScopeMode";
    public static final String CTX_KEY_KNOWLEDGE_DATASET_IDS = "knowledgeDatasetIds";
    public static final String CTX_KEY_KNOWLEDGE_PROJECT_IDS = "knowledgeProjectIds";
    public static final String CTX_KEY_KNOWLEDGE_SCOPE = "knowledgeScope";
    public static final String CTX_KEY_RUN_USAGE_ACCUMULATOR = "waker.run.usageAccumulator";
    static final String CTX_KEY_RUN_STARTED_AT = "waker.run.startedAt";
    static final String CTX_KEY_RUN_INPUT_ESTIMATED_TOKENS = "waker.run.inputEstimatedTokens";
    static final String PRE_OUTPUTS_SNAPSHOT_KEY = "waker.workspace.preOutputsSnapshot";
    private static final int MAX_ERROR_MESSAGE_CHARS = 2000;
    private static final Set<String> OUTPUT_PRODUCING_TOOLS =
            Set.of("write_file", "edit_file", "bash", "generate_image");
    private static final Set<String> ALLOWED_MODES = Set.of("flash", "thinking", "pro", "ultra");
    private static final Set<String> ALLOWED_REASONING_EFFORTS = Set.of("minimal", "low", "medium", "high");
    private static final Set<String> ALLOWED_KNOWLEDGE_SCOPE_MODES = Set.of("all", "disabled", "selected");

    private final String employeeId;
    private final Function<String, Path> sandboxWorkspaceResolver;
    private final boolean hasSandboxTools;
    private final ProjectContextProvider projectContextProvider;
    private final ThreadWorkspaceBridge threadWorkspaceBridge;
    private final ThreadGoalProvider threadGoalProvider;
    private final RunRecorder runRecorder;
    private final String defaultModelName;

    public WakerSessionContextHook(
            String employeeId,
            Path employeeWorkspace,
            boolean hasSandboxTools,
            ProjectContextProvider projectContextProvider,
            ThreadWorkspaceBridge threadWorkspaceBridge) {
        this(
                employeeId,
                ignoredThreadId -> employeeWorkspace,
                hasSandboxTools,
                projectContextProvider,
                threadWorkspaceBridge,
                null);
    }

    public WakerSessionContextHook(
            String employeeId,
            Path employeeWorkspace,
            boolean hasSandboxTools,
            ProjectContextProvider projectContextProvider,
            ThreadWorkspaceBridge threadWorkspaceBridge,
            ThreadGoalProvider threadGoalProvider) {
        this(
                employeeId,
                ignoredThreadId -> employeeWorkspace,
                hasSandboxTools,
                projectContextProvider,
                threadWorkspaceBridge,
                threadGoalProvider);
    }

    public WakerSessionContextHook(
            String employeeId,
            Function<String, Path> sandboxWorkspaceResolver,
            boolean hasSandboxTools,
            ProjectContextProvider projectContextProvider,
            ThreadWorkspaceBridge threadWorkspaceBridge) {
        this(
                employeeId,
                sandboxWorkspaceResolver,
                hasSandboxTools,
                projectContextProvider,
                threadWorkspaceBridge,
                null);
    }

    public WakerSessionContextHook(
            String employeeId,
            Function<String, Path> sandboxWorkspaceResolver,
            boolean hasSandboxTools,
            ProjectContextProvider projectContextProvider,
            ThreadWorkspaceBridge threadWorkspaceBridge,
            ThreadGoalProvider threadGoalProvider) {
        this(
                employeeId,
                sandboxWorkspaceResolver,
                hasSandboxTools,
                projectContextProvider,
                threadWorkspaceBridge,
                threadGoalProvider,
                null,
                null);
    }

    public WakerSessionContextHook(
            String employeeId,
            Path employeeWorkspace,
            boolean hasSandboxTools,
            ProjectContextProvider projectContextProvider,
            ThreadWorkspaceBridge threadWorkspaceBridge,
            ThreadGoalProvider threadGoalProvider,
            RunRecorder runRecorder,
            String defaultModelName) {
        this(
                employeeId,
                ignoredThreadId -> employeeWorkspace,
                hasSandboxTools,
                projectContextProvider,
                threadWorkspaceBridge,
                threadGoalProvider,
                runRecorder,
                defaultModelName);
    }

    public WakerSessionContextHook(
            String employeeId,
            Function<String, Path> sandboxWorkspaceResolver,
            boolean hasSandboxTools,
            ProjectContextProvider projectContextProvider,
            ThreadWorkspaceBridge threadWorkspaceBridge,
            ThreadGoalProvider threadGoalProvider,
            RunRecorder runRecorder,
            String defaultModelName) {
        this.employeeId = employeeId;
        this.sandboxWorkspaceResolver =
                Objects.requireNonNull(sandboxWorkspaceResolver, "sandboxWorkspaceResolver must not be null");
        this.hasSandboxTools = hasSandboxTools;
        this.projectContextProvider = projectContextProvider;
        this.threadWorkspaceBridge = threadWorkspaceBridge;
        this.threadGoalProvider = threadGoalProvider;
        this.runRecorder = runRecorder;
        this.defaultModelName = defaultModelName;
    }

    @Override
    public int priority() {
        return 20;
    }

    @Override
    public <T extends HookEvent> Mono<T> onEvent(T event) {
        if (event instanceof PreCallEvent preCall) {
            return Mono.deferContextual(ctxView -> {
                handlePreCall(preCall, extractRuntimeContext(ctxView));
                return Mono.just(event);
            });
        }
        if (event instanceof PostActingEvent postActing) {
            ToolUseBlock toolUse = postActing.getToolUse();
            String toolName = toolUse == null || toolUse.getName() == null
                    ? ""
                    : toolUse.getName().trim().toLowerCase(Locale.ROOT);
            if (OUTPUT_PRODUCING_TOOLS.contains(toolName)) {
                return Mono.deferContextual(ctxView -> {
                    handlePostSync(extractRuntimeContext(ctxView));
                    return Mono.just(event);
                });
            }
            return Mono.just(event);
        }
        if (event instanceof PostCallEvent postCall) {
            return Mono.deferContextual(ctxView -> {
                RuntimeContext rc = extractRuntimeContext(ctxView);
                handlePostSync(rc);
                handleRunCompleted(postCall, rc);
                return Mono.just(event);
            });
        }
        if (event instanceof ErrorEvent errorEvent) {
            return Mono.deferContextual(ctxView -> {
                RuntimeContext rc = extractRuntimeContext(ctxView);
                handleRunFailed(errorEvent, rc);
                return Mono.just(event);
            });
        }
        return Mono.just(event);
    }

    private void handlePreCall(PreCallEvent event, RuntimeContext runtimeContext) {
        if (runtimeContext == null) {
            return;
        }
        initializeRunTracking(event, runtimeContext);
        String mode = resolveExecutionMode(runtimeContext);
        String reasoningEffort = resolveReasoningEffort(runtimeContext);
        buildExecutionModePrompt(mode, reasoningEffort)
                .filter(WakerSessionContextHook::hasText)
                .ifPresent(block -> {
                    if (!systemPromptContains(event, "<execution_mode")) {
                        event.appendSystemContent("\n\n" + block);
                    }
                });

        resolveKnowledgeScopePrompt(runtimeContext)
                .filter(WakerSessionContextHook::hasText)
                .ifPresent(block -> {
                    if (!systemPromptContains(event, "<knowledge_scope")) {
                        event.appendSystemContent("\n\n" + block);
                    }
                });

        String userId = resolveUserId(runtimeContext);
        String projectId = resolveProjectId(runtimeContext);
        if (projectContextProvider != null && hasText(projectId) && hasText(userId)) {
            try {
                Optional<String> projectBlock = projectContextProvider.buildProjectContextPrompt(projectId, userId);
                projectBlock.filter(WakerSessionContextHook::hasText).ifPresent(block -> {
                    if (!systemPromptContains(event, "<project_context>")) {
                        event.appendSystemContent("\n\n" + block);
                    }
                });
            } catch (Exception ex) {
                log.warn(
                        "Failed to build project context prompt for projectId={} userId={}: {}",
                        projectId,
                        userId,
                        ex.getMessage());
            }
        }

        String threadId = runtimeContext.getSessionId();
        if (hasText(threadId)) {
            String trimmedThreadId = threadId.trim();
            resolveActiveGoalObjective(trimmedThreadId, userId, runtimeContext)
                    .flatMap(WakerSessionContextHook::buildThreadGoalPrompt)
                    .ifPresent(block -> {
                        if (!systemPromptContains(event, "<thread_goal>")) {
                            event.appendSystemContent("\n\n" + block);
                        }
                    });
        }
        if (threadWorkspaceBridge != null && hasText(threadId)) {
            String trimmedThreadId = threadId.trim();
            Path sandboxWorkspace = sandboxWorkspaceResolver.apply(trimmedThreadId);
            if (sandboxWorkspace == null) {
                return;
            }
            try {
                ThreadWorkspaceBridge.PrepareResult prepared = threadWorkspaceBridge.prepareBeforeCall(
                        trimmedThreadId, userId, employeeId, sandboxWorkspace, hasSandboxTools);
                if (prepared != null) {
                    runtimeContext.put(PRE_OUTPUTS_SNAPSHOT_KEY, prepared.preExistingOutputsSnapshot());
                    prepared.promptBlock()
                            .filter(WakerSessionContextHook::hasText)
                            .ifPresent(block -> {
                                if (!systemPromptContains(event, "<thread_workspace>")) {
                                    event.appendSystemContent("\n\n" + block);
                                }
                            });
                }
            } catch (Exception ex) {
                log.warn(
                        "Failed to prepare thread workspace bridge for threadId={} employeeId={}: {}",
                        trimmedThreadId,
                        employeeId,
                        ex.getMessage());
            }
        }
    }

    @SuppressWarnings("unchecked")
    private void handlePostSync(RuntimeContext runtimeContext) {
        if (runtimeContext == null || threadWorkspaceBridge == null) {
            return;
        }
        String threadId = runtimeContext.getSessionId();
        if (!hasText(threadId)) {
            return;
        }
        String trimmedThreadId = threadId.trim();
        Path sandboxWorkspace = sandboxWorkspaceResolver.apply(trimmedThreadId);
        if (sandboxWorkspace == null) {
            return;
        }
        String userId = resolveUserId(runtimeContext);
        try {
            Object rawSnapshot = runtimeContext.get(PRE_OUTPUTS_SNAPSHOT_KEY);
            Map<String, String> snapshot = rawSnapshot instanceof Map<?, ?> map ? (Map<String, String>) map : Map.of();
            int synced = threadWorkspaceBridge.syncOutputsAfterCall(
                    trimmedThreadId, userId, employeeId, sandboxWorkspace, snapshot);
            if (synced > 0) {
                log.debug(
                        "Synced {} output artifact(s) from sandbox back to threadId={} employeeId={}",
                        synced,
                        trimmedThreadId,
                        employeeId);
            }
        } catch (Exception ex) {
            log.warn(
                    "Failed to sync sandbox outputs back for threadId={} employeeId={}: {}",
                    trimmedThreadId,
                    employeeId,
                    ex.getMessage());
        }
    }

    private void initializeRunTracking(PreCallEvent event, RuntimeContext runtimeContext) {
        Object existingAcc = runtimeContext.get(CTX_KEY_RUN_USAGE_ACCUMULATOR);
        boolean reusingAfterCompleted = existingAcc instanceof RunUsageAccumulator prev && prev.isPersisted();
        if (!(existingAcc instanceof RunUsageAccumulator) || reusingAfterCompleted) {
            runtimeContext.put(CTX_KEY_RUN_USAGE_ACCUMULATOR, new RunUsageAccumulator());
            runtimeContext.put(CTX_KEY_RUN_STARTED_AT, Instant.now());
            if (reusingAfterCompleted || !hasText(resolveRunId(runtimeContext))) {
                String generated =
                        "run-" + UUID.randomUUID().toString().replace("-", "").substring(0, 16);
                runtimeContext.put(CTX_KEY_RUN_ID, generated);
            }
        } else {
            if (runtimeContext.get(CTX_KEY_RUN_STARTED_AT) == null) {
                runtimeContext.put(CTX_KEY_RUN_STARTED_AT, Instant.now());
            }
            if (!hasText(resolveRunId(runtimeContext))) {
                String generated =
                        "run-" + UUID.randomUUID().toString().replace("-", "").substring(0, 16);
                runtimeContext.put(CTX_KEY_RUN_ID, generated);
            }
        }
        long inputEstimate = RunUsageAccumulator.estimateTokensForMessages(event.getInputMessages());
        runtimeContext.put(CTX_KEY_RUN_INPUT_ESTIMATED_TOKENS, inputEstimate);
    }

    private void handleRunCompleted(PostCallEvent postCall, RuntimeContext runtimeContext) {
        if (runRecorder == null || runtimeContext == null) {
            return;
        }
        Msg finalMsg = postCall.getFinalMessage();
        String status = (finalMsg != null && finalMsg.getGenerateReason() == GenerateReason.REASONING_STOP_REQUESTED)
                ? "interrupted"
                : "completed";
        persistRunRecord(runtimeContext, status, finalMsg, null, null);
    }

    private void handleRunFailed(ErrorEvent errorEvent, RuntimeContext runtimeContext) {
        if (runRecorder == null || runtimeContext == null) {
            return;
        }
        Throwable err = errorEvent.getError();
        String errCode = err == null ? "RUN_ERROR" : err.getClass().getSimpleName();
        String errMsg = err == null || !hasText(err.getMessage())
                ? (err == null ? "Unknown run error" : err.getClass().getSimpleName())
                : err.getMessage().trim();
        if (errMsg.length() > MAX_ERROR_MESSAGE_CHARS) {
            errMsg = errMsg.substring(0, MAX_ERROR_MESSAGE_CHARS);
        }
        persistRunRecord(runtimeContext, "failed", null, errCode, errMsg);
    }

    private void persistRunRecord(
            RuntimeContext runtimeContext, String status, Msg finalMsg, String errorCode, String errorMessage) {
        Object rawAcc = runtimeContext.get(CTX_KEY_RUN_USAGE_ACCUMULATOR);
        RunUsageAccumulator acc = rawAcc instanceof RunUsageAccumulator a ? a : new RunUsageAccumulator();
        if (!acc.markPersisted()) {
            return;
        }

        String runId = resolveRunId(runtimeContext);
        if (!hasText(runId)) {
            runId = "run-" + UUID.randomUUID().toString().replace("-", "").substring(0, 16);
        }
        String threadId = runtimeContext.getSessionId();
        if (!hasText(threadId)) {
            threadId = "session-default";
        }
        String userId = resolveUserId(runtimeContext);
        if (!hasText(userId)) {
            userId = "system";
        }
        Instant startedAt = runtimeContext.get(CTX_KEY_RUN_STARTED_AT) instanceof Instant inst ? inst : Instant.now();
        Instant finishedAt = Instant.now();
        if (finishedAt.isBefore(startedAt)) {
            finishedAt = startedAt;
        }

        // Fallback when model bypassed PriorityGuardedModel or returned no usage chunks
        if (acc.llmCalls() == 0) {
            ChatUsage msgUsage = finalMsg != null ? finalMsg.getChatUsage() : null;
            if (msgUsage != null
                    && (msgUsage.getInputTokens() > 0
                            || msgUsage.getOutputTokens() > 0
                            || msgUsage.getTotalTokens() > 0)) {
                acc.recordLlmCall(
                        resolveModelName(runtimeContext, acc),
                        msgUsage.getInputTokens(),
                        msgUsage.getOutputTokens(),
                        msgUsage.getCachedTokens(),
                        msgUsage.getTotalTokens(),
                        false);
            } else {
                long estIn = runtimeContext.get(CTX_KEY_RUN_INPUT_ESTIMATED_TOKENS) instanceof Number n
                        ? Math.max(0L, n.longValue())
                        : 0L;
                long estOut =
                        finalMsg != null ? RunUsageAccumulator.estimateTokensForBlocks(finalMsg.getContent()) : 0L;
                if (estIn > 0L || estOut > 0L) {
                    acc.recordLlmCall(resolveModelName(runtimeContext, acc), estIn, estOut, 0L, estIn + estOut, true);
                }
            }
        }

        String modelName = resolveModelName(runtimeContext, acc);
        try {
            runRecorder.recordRun(new RunRecorder.RecordedRun(
                    runId,
                    threadId.trim(),
                    userId.trim(),
                    employeeId,
                    status,
                    modelName,
                    acc.inputTokens(),
                    acc.outputTokens(),
                    acc.cachedTokens(),
                    acc.totalTokens(),
                    acc.lastContextTokens(),
                    acc.llmCalls(),
                    acc.isEstimated(),
                    startedAt,
                    finishedAt,
                    errorCode,
                    errorMessage));
        } catch (Exception ex) {
            log.warn("Failed to record run usage for runId={} threadId={}: {}", runId, threadId, ex.getMessage());
        }
    }

    private String resolveModelName(RuntimeContext runtimeContext, RunUsageAccumulator acc) {
        if (acc != null && hasText(acc.lastModelName())) {
            return acc.lastModelName().trim();
        }
        if (runtimeContext != null) {
            Object raw = runtimeContext.get(CTX_KEY_MODEL_NAME);
            if (raw == null) {
                raw = runtimeContext.get("model_name");
            }
            if (raw != null && hasText(String.valueOf(raw))) {
                return String.valueOf(raw).trim();
            }
        }
        return hasText(defaultModelName) ? defaultModelName.trim() : null;
    }

    private static String resolveRunId(RuntimeContext runtimeContext) {
        if (runtimeContext == null) {
            return null;
        }
        Object raw = runtimeContext.get(CTX_KEY_RUN_ID);
        if (raw == null) {
            raw = runtimeContext.get("run_id");
        }
        if (raw == null) {
            return null;
        }
        String trimmed = String.valueOf(raw).trim();
        return trimmed.isEmpty() ? null : trimmed;
    }

    private static boolean systemPromptContains(PreCallEvent event, String marker) {
        Msg existingSys = event.getSystemMessage();
        String text = existingSys == null ? null : existingSys.getTextContent();
        return text != null && text.contains(marker);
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

    private static String resolveUserId(RuntimeContext runtimeContext) {
        if (runtimeContext != null && hasText(runtimeContext.getUserId())) {
            return runtimeContext.getUserId().trim();
        }
        String traceUser = TraceContext.current().userId();
        return hasText(traceUser) ? traceUser.trim() : null;
    }

    private static String resolveProjectId(RuntimeContext runtimeContext) {
        if (runtimeContext == null) {
            return null;
        }
        Object raw = runtimeContext.get("projectId");
        if (raw == null) {
            raw = runtimeContext.get("project_id");
        }
        if (raw == null) {
            return null;
        }
        String s = String.valueOf(raw).trim();
        return s.isEmpty() ? null : s;
    }

    public static Optional<String> buildThreadGoalPrompt(String rawObjective) {
        if (!hasText(rawObjective)) {
            return Optional.empty();
        }
        String objective = rawObjective.trim();
        StringBuilder sb = new StringBuilder();
        sb.append("<thread_goal>\n");
        sb.append("Active Thread Goal (persists across turns until explicitly cleared by the user):\n");
        sb.append(objective).append("\n\n");
        sb.append("Keep every step aligned with this goal and verify completion criteria before concluding.\n");
        sb.append("</thread_goal>");
        return Optional.of(sb.toString());
    }

    private Optional<String> resolveActiveGoalObjective(String threadId, String userId, RuntimeContext runtimeContext) {
        if (threadGoalProvider != null) {
            try {
                Optional<String> fromProvider = threadGoalProvider.resolveActiveGoalObjective(threadId, userId);
                if (fromProvider != null && fromProvider.isPresent() && hasText(fromProvider.get())) {
                    return Optional.of(fromProvider.get().trim());
                }
                // Authoritative provider returned empty (goal unset or cleared)
                return Optional.empty();
            } catch (Exception ex) {
                log.warn(
                        "Failed to resolve active goal for threadId={} userId={}: {}",
                        threadId,
                        userId,
                        ex.getMessage());
            }
        }
        if (runtimeContext != null) {
            Object raw = runtimeContext.get(CTX_KEY_THREAD_GOAL);
            if (raw == null) {
                raw = runtimeContext.get("thread_goal");
            }
            if (raw != null && hasText(String.valueOf(raw))) {
                return Optional.of(String.valueOf(raw).trim());
            }
        }
        return Optional.empty();
    }

    public static Optional<String> buildExecutionModePrompt(String rawMode, String rawReasoningEffort) {
        String mode = normalizeAllowed(rawMode, ALLOWED_MODES);
        String effort = normalizeAllowed(rawReasoningEffort, ALLOWED_REASONING_EFFORTS);
        if (mode == null && effort == null) {
            return Optional.empty();
        }
        StringBuilder sb = new StringBuilder();
        if (mode != null) {
            sb.append("<execution_mode mode=\"").append(mode).append("\">\n");
            switch (mode) {
                case "flash" -> sb.append("Execution Tier: Flash（闪速模式）。直接高效响应用户核心问题，保持结论简洁明了，避免冗长铺垫与不必要的工具往返。");
                case "thinking" -> sb.append(
                        "Execution Tier: Thinking（深度思考模式）。先系统分析问题背景、关键逻辑与边界条件，再给出严谨清晰的解答，在响应效率与准确性之间取得平衡。");
                case "pro" -> sb.append(
                        "Execution Tier: Pro（规划执行模式）。先制定清晰的分步执行计划，按步骤调用必要工具并核验关键结论，确认无遗漏或逻辑矛盾后再交付最终结果。");
                case "ultra" -> sb.append(
                        "Execution Tier: Ultra（深度协同模式）。面对复杂多步骤任务，先深度分解子目标与依赖关系，充分调用工具收集一手证据，并对关键结论进行多维度交叉验证与反推复核后再交付高质量成果。");
                default -> {}
            }
        } else {
            sb.append("<execution_mode>\n");
        }
        if (effort != null) {
            if (mode != null) {
                sb.append("\n");
            }
            String effortHint =
                    switch (effort) {
                        case "minimal" -> "minimal（最低：检索 + 直接输出）";
                        case "low" -> "low（低：简单逻辑校验 + 浅层推演）";
                        case "medium" -> "medium（中：多层逻辑分析 + 基础验证）";
                        case "high" -> "high（高：全维度逻辑推演 + 多路径验证 + 反推校验）";
                        default -> effort;
                    };
            sb.append("Reasoning Depth Guidance (local prompt context only): ")
                    .append(effortHint)
                    .append("。");
        }
        sb.append("\n</execution_mode>");
        return Optional.of(sb.toString());
    }

    private static String resolveExecutionMode(RuntimeContext runtimeContext) {
        if (runtimeContext == null) {
            return null;
        }
        Object raw = runtimeContext.get(CTX_KEY_MODE);
        return raw == null ? null : normalizeAllowed(String.valueOf(raw), ALLOWED_MODES);
    }

    private static String resolveReasoningEffort(RuntimeContext runtimeContext) {
        if (runtimeContext == null) {
            return null;
        }
        Object raw = runtimeContext.get(CTX_KEY_REASONING_EFFORT);
        if (raw == null) {
            raw = runtimeContext.get("reasoning_effort");
        }
        return raw == null ? null : normalizeAllowed(String.valueOf(raw), ALLOWED_REASONING_EFFORTS);
    }

    public static Optional<String> buildKnowledgeScopePrompt(
            String rawMode, List<String> datasetIds, List<String> projectIds) {
        String mode = normalizeAllowed(rawMode, ALLOWED_KNOWLEDGE_SCOPE_MODES);
        if (mode == null) {
            return Optional.empty();
        }
        if ("all".equals(mode)) {
            return Optional.of(
                    """
                    <knowledge_scope mode="all">
                    Knowledge Retrieval Policy: ALL authorized sources enabled.
                    When answering questions about uploaded documents, project materials, specifications, or enterprise knowledge, call `knowledge_search` directly—even if the conversation is not bound to a single project, `knowledge_search` automatically searches across all of the user's active project document shelves and external knowledge bases.
                    </knowledge_scope>"""
                            .trim());
        }
        StringBuilder sb = new StringBuilder();
        sb.append("<knowledge_scope mode=\"").append(mode).append("\">\n");
        if ("disabled".equals(mode)) {
            sb.append("Knowledge Retrieval Policy: DISABLED for this conversation turn.\n");
            sb.append(
                    "Do NOT call knowledge_search or retrieve from enterprise knowledge bases or project document libraries. ");
            sb.append("Answer using only the current conversation context and your general knowledge.");
        } else {
            List<String> cleanProjects = sanitizeIds(projectIds);
            List<String> cleanDatasets = sanitizeIds(datasetIds);
            sb.append("Knowledge Retrieval Policy: SELECTED scope only.\n");
            if (cleanProjects.isEmpty() && cleanDatasets.isEmpty()) {
                sb.append(
                        "No project libraries or external datasets are selected; do not retrieve from outside sources.");
            } else {
                sb.append("Restrict any knowledge_search retrieval strictly to the authorized sources below:\n");
                if (!cleanProjects.isEmpty()) {
                    sb.append("- Allowed Project IDs: ")
                            .append(String.join(", ", cleanProjects))
                            .append("\n");
                }
                if (!cleanDatasets.isEmpty()) {
                    sb.append("- Allowed External Dataset IDs: ")
                            .append(String.join(", ", cleanDatasets))
                            .append("\n");
                }
                sb.append("Do not reference or query knowledge sources outside this selected scope.");
            }
        }
        sb.append("\n</knowledge_scope>");
        return Optional.of(sb.toString());
    }

    private static Optional<String> resolveKnowledgeScopePrompt(RuntimeContext runtimeContext) {
        if (runtimeContext == null) {
            return Optional.empty();
        }
        String mode = null;
        Object rawMode = runtimeContext.get(CTX_KEY_KNOWLEDGE_SCOPE_MODE);
        if (rawMode != null) {
            mode = String.valueOf(rawMode);
        }
        List<String> datasetIds = extractStringList(runtimeContext.get(CTX_KEY_KNOWLEDGE_DATASET_IDS));
        List<String> projectIds = extractStringList(runtimeContext.get(CTX_KEY_KNOWLEDGE_PROJECT_IDS));

        Object rawScope = runtimeContext.get(CTX_KEY_KNOWLEDGE_SCOPE);
        if (rawScope instanceof Map<?, ?> scopeMap) {
            if (!hasText(mode) && scopeMap.get("mode") != null) {
                mode = String.valueOf(scopeMap.get("mode"));
            }
            if (datasetIds.isEmpty()) {
                Object ds =
                        scopeMap.containsKey("datasetIds") ? scopeMap.get("datasetIds") : scopeMap.get("dataset_ids");
                datasetIds = extractStringList(ds);
            }
            if (projectIds.isEmpty()) {
                Object ps =
                        scopeMap.containsKey("projectIds") ? scopeMap.get("projectIds") : scopeMap.get("project_ids");
                projectIds = extractStringList(ps);
            }
        }
        return buildKnowledgeScopePrompt(mode, datasetIds, projectIds);
    }

    private static List<String> extractStringList(Object raw) {
        if (raw == null) {
            return List.of();
        }
        Set<String> out = new LinkedHashSet<>();
        if (raw instanceof Collection<?> col) {
            for (Object item : col) {
                if (item != null && hasText(String.valueOf(item))) {
                    out.add(String.valueOf(item).trim());
                }
            }
        } else if (raw instanceof String s && hasText(s)) {
            out.add(s.trim());
        }
        return List.copyOf(out);
    }

    private static List<String> sanitizeIds(List<String> ids) {
        if (ids == null || ids.isEmpty()) {
            return List.of();
        }
        Set<String> out = new LinkedHashSet<>();
        for (String id : ids) {
            if (hasText(id)) {
                out.add(id.trim());
            }
        }
        return List.copyOf(out);
    }

    private static String normalizeAllowed(String raw, Set<String> allowed) {
        if (!hasText(raw)) {
            return null;
        }
        String normalized = raw.trim().toLowerCase(Locale.ROOT);
        return allowed.contains(normalized) ? normalized : null;
    }

    private static boolean hasText(String s) {
        return s != null && !s.isBlank();
    }
}
