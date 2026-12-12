package com.waker.runtime.agent;

import com.waker.common.trace.TraceContext;
import io.agentscope.core.agent.AgentBase;
import io.agentscope.core.agent.RuntimeContext;
import io.agentscope.core.hook.Hook;
import io.agentscope.core.hook.HookEvent;
import io.agentscope.core.hook.PostActingEvent;
import io.agentscope.core.hook.PostCallEvent;
import io.agentscope.core.hook.PreCallEvent;
import io.agentscope.core.message.Msg;
import io.agentscope.core.message.ToolUseBlock;
import java.nio.file.Path;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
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
    static final String PRE_OUTPUTS_SNAPSHOT_KEY = "waker.workspace.preOutputsSnapshot";
    private static final Set<String> OUTPUT_PRODUCING_TOOLS = Set.of("write_file", "edit_file", "bash");

    private final String employeeId;
    private final Function<String, Path> sandboxWorkspaceResolver;
    private final boolean hasSandboxTools;
    private final ProjectContextProvider projectContextProvider;
    private final ThreadWorkspaceBridge threadWorkspaceBridge;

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
                threadWorkspaceBridge);
    }

    public WakerSessionContextHook(
            String employeeId,
            Function<String, Path> sandboxWorkspaceResolver,
            boolean hasSandboxTools,
            ProjectContextProvider projectContextProvider,
            ThreadWorkspaceBridge threadWorkspaceBridge) {
        this.employeeId = employeeId;
        this.sandboxWorkspaceResolver =
                Objects.requireNonNull(sandboxWorkspaceResolver, "sandboxWorkspaceResolver must not be null");
        this.hasSandboxTools = hasSandboxTools;
        this.projectContextProvider = projectContextProvider;
        this.threadWorkspaceBridge = threadWorkspaceBridge;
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
        if (event instanceof PostCallEvent) {
            return Mono.deferContextual(ctxView -> {
                handlePostSync(extractRuntimeContext(ctxView));
                return Mono.just(event);
            });
        }
        return Mono.just(event);
    }

    private void handlePreCall(PreCallEvent event, RuntimeContext runtimeContext) {
        if (runtimeContext == null) {
            return;
        }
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

    private static boolean hasText(String s) {
        return s != null && !s.isBlank();
    }
}
