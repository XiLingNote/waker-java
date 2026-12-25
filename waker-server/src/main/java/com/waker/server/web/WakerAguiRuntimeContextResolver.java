package com.waker.server.web;

import com.waker.common.error.ErrorCode;
import com.waker.common.error.WakerException;
import com.waker.common.trace.TraceContext;
import com.waker.runtime.agent.WakerSessionContextHook;
import com.waker.server.auth.AuthContext;
import com.waker.server.auth.AuthenticatedUser;
import com.waker.server.workspace.ThreadWorkspaceAccessService;
import com.waker.storage.project.ProjectRepository;
import com.waker.storage.thread.ThreadMetaJsonHelper;
import com.waker.storage.thread.ThreadMetaRecord;
import io.agentscope.core.agent.RuntimeContext;
import io.agentscope.core.agui.model.RunAgentInput;
import io.agentscope.core.agui.runtime.AguiRuntimeContextRequest;
import io.agentscope.core.agui.runtime.AguiRuntimeContextResolver;
import jakarta.servlet.http.HttpServletRequest;
import java.util.Collection;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.stereotype.Component;

/**
 * Resolves AgentScope {@link RuntimeContext} for every AG-UI SSE request by:
 * <ol>
 *   <li>Propagating the authenticated {@code userId} (reading the request attribute populated by
 *       {@link TraceAndAuthFilter} so async AG-UI worker threads never lose {@link AuthContext}) and {@code threadId}
 *       ({@code sessionId});</li>
 *   <li>Validating cross-user {@code threadId} ownership before allowing execution or metadata binding;</li>
 *   <li>Propagating a validated {@code projectId} from {@code forwardedProps} (binding it to {@code threads_meta})
 *       or falling back to the thread's persisted {@code project_id} when omitted.</li>
 * </ol>
 */
@Component
public final class WakerAguiRuntimeContextResolver implements AguiRuntimeContextResolver {

    private static final Logger log = LoggerFactory.getLogger(WakerAguiRuntimeContextResolver.class);
    private static final Set<String> ALLOWED_MODES = Set.of("flash", "thinking", "pro", "ultra");
    private static final Set<String> ALLOWED_REASONING_EFFORTS = Set.of("minimal", "low", "medium", "high");
    private static final Set<String> ALLOWED_APPROVAL_MODES = Set.of("ask", "auto", "full");
    private static final Set<String> ALLOWED_KNOWLEDGE_SCOPE_MODES = Set.of("all", "disabled", "selected");
    private static final int MAX_KNOWLEDGE_SCOPE_IDS = 100;
    private static final int MAX_KNOWLEDGE_ID_LENGTH = 256;

    private final ProjectRepository projectRepository;
    private final ThreadWorkspaceAccessService threadWorkspaceAccessService;

    public WakerAguiRuntimeContextResolver(
            ObjectProvider<ProjectRepository> projectRepositoryProvider,
            ObjectProvider<ThreadWorkspaceAccessService> threadAccessProvider) {
        this.projectRepository = projectRepositoryProvider == null ? null : projectRepositoryProvider.getIfAvailable();
        this.threadWorkspaceAccessService = threadAccessProvider == null ? null : threadAccessProvider.getIfAvailable();
    }

    @Override
    public RuntimeContext resolve(AguiRuntimeContextRequest<?> request) {
        RuntimeContext.Builder builder = RuntimeContext.builder();

        String userId = resolveCurrentUserId(request);
        if (userId != null) {
            builder.userId(userId);
        }

        RunAgentInput input = request == null ? null : request.getInput();
        String threadId = input == null ? null : normalizeNullable(input.getThreadId());
        if (threadId != null) {
            builder.sessionId(threadId);
        }
        String runId = input == null ? null : normalizeNullable(input.getRunId());
        if (runId != null) {
            builder.put(WakerSessionContextHook.CTX_KEY_RUN_ID, runId);
        }

        Optional<ThreadMetaRecord> existingThread = Optional.empty();
        if (threadId != null && userId != null && threadWorkspaceAccessService != null) {
            existingThread = threadWorkspaceAccessService.checkReadableIfExists(threadId, userId);
        }

        String forwardedProjectId = extractForwardedProjectId(input);
        String effectiveProjectId = null;
        if (forwardedProjectId != null) {
            if (userId != null && isOwnedProject(forwardedProjectId, userId)) {
                effectiveProjectId = forwardedProjectId;
            } else {
                log.warn(
                        "Ignoring non-owned forwarded projectId={} for userId={} threadId={}",
                        forwardedProjectId,
                        userId,
                        threadId);
            }
        } else if (existingThread.isPresent()) {
            String persistedProjectId = normalizeNullable(existingThread.get().projectId());
            if (persistedProjectId != null && userId != null && isOwnedProject(persistedProjectId, userId)) {
                effectiveProjectId = persistedProjectId;
            }
        }

        if (effectiveProjectId != null) {
            builder.put("projectId", effectiveProjectId);
            if (threadId != null && userId != null && threadWorkspaceAccessService != null) {
                try {
                    threadWorkspaceAccessService.bindProjectIfPresent(threadId, userId, effectiveProjectId);
                } catch (WakerException ex) {
                    if (ex.errorCode() == ErrorCode.NOT_FOUND) {
                        throw ex;
                    }
                    log.debug(
                            "Failed to bind AG-UI thread {} to project {}: {}",
                            threadId,
                            effectiveProjectId,
                            ex.getMessage());
                } catch (Exception ex) {
                    log.debug(
                            "Failed to bind AG-UI thread {} to project {}: {}",
                            threadId,
                            effectiveProjectId,
                            ex.getMessage());
                }
            }
        } else if (existingThread.isEmpty()
                && threadId != null
                && userId != null
                && threadWorkspaceAccessService != null) {
            try {
                threadWorkspaceAccessService.ensureOwnedThread(threadId, userId);
            } catch (WakerException ex) {
                if (ex.errorCode() == ErrorCode.NOT_FOUND) {
                    throw ex;
                }
                log.debug("Failed to lazily register owned AG-UI thread {}: {}", threadId, ex.getMessage());
            } catch (Exception ex) {
                log.debug("Failed to lazily register owned AG-UI thread {}: {}", threadId, ex.getMessage());
            }
        }

        if (existingThread.isPresent()) {
            ThreadMetaJsonHelper.extractActiveGoalObjective(existingThread.get().goalStateJson())
                    .ifPresent(objective -> builder.put(WakerSessionContextHook.CTX_KEY_THREAD_GOAL, objective));
        }

        String forwardedMode = extractForwardedEnum(input, ALLOWED_MODES, "mode", "agent_mode");
        if (forwardedMode != null) {
            builder.put(WakerSessionContextHook.CTX_KEY_MODE, forwardedMode);
        }
        String forwardedModelName = extractForwardedString(input, "modelName", "model_name");
        if (forwardedModelName != null) {
            builder.put(WakerSessionContextHook.CTX_KEY_MODEL_NAME, forwardedModelName);
        }
        // Stored only in RuntimeContext for local prompt guidance / observability; never forwarded to LiteLLM API body.
        String forwardedReasoningEffort =
                extractForwardedEnum(input, ALLOWED_REASONING_EFFORTS, "reasoningEffort", "reasoning_effort");
        if (forwardedReasoningEffort != null) {
            builder.put(WakerSessionContextHook.CTX_KEY_REASONING_EFFORT, forwardedReasoningEffort);
        }
        String forwardedApprovalMode = extractForwardedEnum(
                input, ALLOWED_APPROVAL_MODES, "approvalMode", "approval_mode", "tool_approval_mode");
        if ("full".equals(forwardedApprovalMode) && !isCurrentUserAdmin(request)) {
            log.warn(
                    "Downgrading client-requested approvalMode='full' to 'ask' for non-admin userId={} threadId={}",
                    userId,
                    threadId);
            forwardedApprovalMode = "ask";
        }
        String effectiveApprovalMode = forwardedApprovalMode != null ? forwardedApprovalMode : "auto";
        builder.put(WakerSessionContextHook.CTX_KEY_APPROVAL_MODE, effectiveApprovalMode);

        applyForwardedKnowledgeScope(input, userId, threadId, builder);

        return builder.build();
    }

    private void applyForwardedKnowledgeScope(
            RunAgentInput input, String userId, String threadId, RuntimeContext.Builder builder) {
        if (input == null) {
            return;
        }
        Map<String, Object> forwarded = input.getForwardedProps();
        if (forwarded == null || forwarded.isEmpty()) {
            return;
        }
        Object rawScopeObj = forwarded.containsKey("knowledgeScope")
                ? forwarded.get("knowledgeScope")
                : forwarded.get("knowledge_scope");
        if (!(rawScopeObj instanceof Map<?, ?> scopeMap)) {
            return;
        }

        String rawMode = scopeMap.get("mode") == null ? null : normalizeNullable(String.valueOf(scopeMap.get("mode")));
        String mode = rawMode == null ? "all" : rawMode.toLowerCase(Locale.ROOT);
        if (!ALLOWED_KNOWLEDGE_SCOPE_MODES.contains(mode)) {
            log.debug(
                    "Ignoring unsupported forwardedProps.knowledgeScope.mode '{}' for threadId={}", rawMode, threadId);
            return;
        }

        List<String> datasetIds = List.of();
        List<String> ownedProjectIds = List.of();
        if ("selected".equals(mode)) {
            Object rawDatasets =
                    scopeMap.containsKey("datasetIds") ? scopeMap.get("datasetIds") : scopeMap.get("dataset_ids");
            datasetIds = extractSafeIdList(rawDatasets);

            Object rawProjects =
                    scopeMap.containsKey("projectIds") ? scopeMap.get("projectIds") : scopeMap.get("project_ids");
            List<String> candidateProjects = extractSafeIdList(rawProjects);
            if (!candidateProjects.isEmpty()) {
                Set<String> validProjects = new LinkedHashSet<>();
                for (String pid : candidateProjects) {
                    if (userId != null && isOwnedProject(pid, userId)) {
                        validProjects.add(pid);
                    } else {
                        log.warn(
                                "Ignoring non-owned knowledgeScope projectId={} for userId={} threadId={}",
                                pid,
                                userId,
                                threadId);
                    }
                }
                ownedProjectIds = List.copyOf(validProjects);
            }
        }

        Map<String, Object> normalizedScope = new LinkedHashMap<>();
        normalizedScope.put("mode", mode);
        normalizedScope.put("datasetIds", datasetIds);
        normalizedScope.put("projectIds", ownedProjectIds);

        builder.put(WakerSessionContextHook.CTX_KEY_KNOWLEDGE_SCOPE_MODE, mode);
        builder.put(WakerSessionContextHook.CTX_KEY_KNOWLEDGE_DATASET_IDS, datasetIds);
        builder.put(WakerSessionContextHook.CTX_KEY_KNOWLEDGE_PROJECT_IDS, ownedProjectIds);
        builder.put(WakerSessionContextHook.CTX_KEY_KNOWLEDGE_SCOPE, Map.copyOf(normalizedScope));
    }

    private static List<String> extractSafeIdList(Object raw) {
        if (raw == null) {
            return List.of();
        }
        Set<String> ids = new LinkedHashSet<>();
        if (raw instanceof Collection<?> col) {
            for (Object entry : col) {
                if (entry == null) {
                    continue;
                }
                String clean = normalizeNullable(String.valueOf(entry));
                if (clean != null && clean.length() <= MAX_KNOWLEDGE_ID_LENGTH) {
                    ids.add(clean);
                    if (ids.size() >= MAX_KNOWLEDGE_SCOPE_IDS) {
                        break;
                    }
                }
            }
        } else if (raw instanceof String single) {
            String clean = normalizeNullable(single);
            if (clean != null && clean.length() <= MAX_KNOWLEDGE_ID_LENGTH) {
                ids.add(clean);
            }
        }
        return List.copyOf(ids);
    }

    private boolean isOwnedProject(String projectId, String userId) {
        if (projectRepository == null) {
            return true;
        }
        return projectRepository.findByIdAndUser(projectId, userId).isPresent();
    }

    private static boolean isCurrentUserAdmin(AguiRuntimeContextRequest<?> request) {
        if (request != null && request.getNativeRequest() instanceof HttpServletRequest servletRequest) {
            Object attr = servletRequest.getAttribute(TraceAndAuthFilter.AUTHENTICATED_USER_ATTR);
            if (attr instanceof AuthenticatedUser user) {
                return user.isAdmin();
            }
        }
        AuthenticatedUser current = AuthContext.current();
        return current != null && current.isAdmin();
    }

    private static String resolveCurrentUserId(AguiRuntimeContextRequest<?> request) {
        if (request != null && request.getNativeRequest() instanceof HttpServletRequest servletRequest) {
            Object attr = servletRequest.getAttribute(TraceAndAuthFilter.AUTHENTICATED_USER_ATTR);
            if (attr instanceof AuthenticatedUser user
                    && user.userId() != null
                    && !user.userId().isBlank()) {
                return user.userId().trim();
            }
        }
        AuthenticatedUser current = AuthContext.current();
        if (current != null && current.userId() != null && !current.userId().isBlank()) {
            return current.userId().trim();
        }
        String traceUser = TraceContext.current().userId();
        return normalizeNullable(traceUser);
    }

    private static String extractForwardedProjectId(RunAgentInput input) {
        return extractForwardedString(input, "projectId", "project_id");
    }

    private static String extractForwardedString(RunAgentInput input, String... keys) {
        if (input == null) {
            return null;
        }
        Map<String, Object> forwarded = input.getForwardedProps();
        if (forwarded == null || forwarded.isEmpty()) {
            return null;
        }
        for (String key : keys) {
            Object raw = forwarded.get(key);
            if (raw != null) {
                String normalized = normalizeNullable(String.valueOf(raw));
                if (normalized != null) {
                    return normalized;
                }
            }
        }
        return null;
    }

    private static String extractForwardedEnum(RunAgentInput input, Set<String> allowed, String... keys) {
        String raw = extractForwardedString(input, keys);
        if (raw == null) {
            return null;
        }
        String lower = raw.toLowerCase(Locale.ROOT);
        if (allowed.contains(lower)) {
            return lower;
        }
        log.debug("Ignoring unsupported AG-UI forwardedProps value '{}' for keys {}", raw, List.of(keys));
        return null;
    }

    private static String normalizeNullable(String raw) {
        if (raw == null) {
            return null;
        }
        String trimmed = raw.trim();
        return trimmed.isEmpty() ? null : trimmed;
    }
}
