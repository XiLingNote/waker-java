package com.waker.server.web;

import com.waker.common.error.ErrorCode;
import com.waker.common.error.WakerException;
import com.waker.common.trace.TraceContext;
import com.waker.server.auth.AuthContext;
import com.waker.server.auth.AuthenticatedUser;
import com.waker.server.workspace.ThreadWorkspaceAccessService;
import com.waker.storage.project.ProjectRepository;
import com.waker.storage.thread.ThreadMetaRecord;
import io.agentscope.core.agent.RuntimeContext;
import io.agentscope.core.agui.model.RunAgentInput;
import io.agentscope.core.agui.runtime.AguiRuntimeContextRequest;
import io.agentscope.core.agui.runtime.AguiRuntimeContextResolver;
import jakarta.servlet.http.HttpServletRequest;
import java.util.Map;
import java.util.Optional;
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

        return builder.build();
    }

    private boolean isOwnedProject(String projectId, String userId) {
        if (projectRepository == null) {
            return true;
        }
        return projectRepository.findByIdAndUser(projectId, userId).isPresent();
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
        if (input == null) {
            return null;
        }
        Map<String, Object> forwarded = input.getForwardedProps();
        if (forwarded == null || forwarded.isEmpty()) {
            return null;
        }
        Object raw = forwarded.get("projectId");
        if (raw == null) {
            raw = forwarded.get("project_id");
        }
        return raw == null ? null : normalizeNullable(String.valueOf(raw));
    }

    private static String normalizeNullable(String raw) {
        if (raw == null) {
            return null;
        }
        String trimmed = raw.trim();
        return trimmed.isEmpty() ? null : trimmed;
    }
}
