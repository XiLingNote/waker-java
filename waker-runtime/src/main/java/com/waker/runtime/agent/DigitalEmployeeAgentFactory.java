package com.waker.runtime.agent;

import com.waker.common.error.WakerException;
import com.waker.runtime.config.WakerRuntimeProperties;
import com.waker.runtime.employee.DigitalEmployeeProfile;
import com.waker.runtime.employee.DigitalEmployeeRegistry;
import com.waker.runtime.llm.WakerLlmModelFactory;
import com.waker.runtime.studio.AgentScopeStudioLifecycle;
import io.agentscope.core.hook.Hook;
import io.agentscope.core.model.Model;
import io.agentscope.core.state.AgentStateStore;
import io.agentscope.harness.agent.HarnessAgent;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Locale;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.locks.ReentrantLock;
import java.util.stream.Collectors;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.DisposableBean;

/**
 * Dynamically builds and manages AgentScope {@link HarnessAgent} instances for Waker digital employees.
 * Each employee receives an isolated workspace directory, dedicated persona prompt, guarded LLM model, and shared
 * {@link AgentStateStore} for multi-session isolation by {@code sessionId}.
 */
public final class DigitalEmployeeAgentFactory implements AutoCloseable, DisposableBean {

    private static final Logger log = LoggerFactory.getLogger(DigitalEmployeeAgentFactory.class);

    private final DigitalEmployeeRegistry employeeRegistry;
    private final WakerLlmModelFactory modelFactory;
    private final WakerRuntimeProperties properties;
    private final AgentStateStore stateStore;
    private final AgentScopeStudioLifecycle studioLifecycle;

    private final ConcurrentHashMap<String, ManagedAgent> managedAgents = new ConcurrentHashMap<>();
    private final ConcurrentHashMap<String, ReentrantLock> employeeLocks = new ConcurrentHashMap<>();

    public DigitalEmployeeAgentFactory(
            DigitalEmployeeRegistry employeeRegistry,
            WakerLlmModelFactory modelFactory,
            WakerRuntimeProperties properties,
            AgentStateStore stateStore,
            AgentScopeStudioLifecycle studioLifecycle) {
        this.employeeRegistry = Objects.requireNonNull(employeeRegistry, "employeeRegistry must not be null");
        this.modelFactory = Objects.requireNonNull(modelFactory, "modelFactory must not be null");
        this.properties = Objects.requireNonNull(properties, "properties must not be null");
        this.stateStore = Objects.requireNonNull(stateStore, "stateStore must not be null");
        this.studioLifecycle = Objects.requireNonNull(studioLifecycle, "studioLifecycle must not be null");
    }

    /**
     * Resolve an enabled employee by ID and return a cached {@link HarnessAgent}, rebuilding it transparently if the
     * underlying {@link DigitalEmployeeProfile} changed.
     */
    public HarnessAgent getOrCreateAgent(String employeeId) {
        DigitalEmployeeProfile profile = requireEnabledProfile(employeeId);
        ManagedAgent existing = managedAgents.get(profile.employeeId());
        if (existing != null && existing.profile().equals(profile)) {
            return existing.agent();
        }

        ReentrantLock lock = employeeLocks.computeIfAbsent(profile.employeeId(), key -> new ReentrantLock());
        lock.lock();
        HarnessAgent previousToClose = null;
        try {
            DigitalEmployeeProfile latest = requireEnabledProfile(profile.employeeId());
            ManagedAgent current = managedAgents.get(latest.employeeId());
            if (current != null && current.profile().equals(latest)) {
                return current.agent();
            }
            HarnessAgent created = createAgent(latest);
            ManagedAgent replaced = managedAgents.put(latest.employeeId(), new ManagedAgent(latest, created));
            if (replaced != null) {
                previousToClose = replaced.agent();
            }
            return created;
        } finally {
            lock.unlock();
            if (previousToClose != null) {
                closeQuietly(previousToClose, profile.employeeId());
            }
        }
    }

    /**
     * Build a fresh, uncached {@link HarnessAgent} for the specified enabled employee ID.
     */
    public HarnessAgent createAgent(String employeeId) {
        return createAgent(requireEnabledProfile(employeeId));
    }

    /**
     * Build a fresh, uncached {@link HarnessAgent} from the given {@link DigitalEmployeeProfile}.
     */
    public HarnessAgent createAgent(DigitalEmployeeProfile profile) {
        Objects.requireNonNull(profile, "profile must not be null");
        if (!profile.enabled()) {
            throw new WakerException("EMPLOYEE_DISABLED", "Digital employee is disabled: " + profile.employeeId());
        }

        Path workspacePath = resolveWorkspace(profile);
        ensureWorkspaceDirectory(workspacePath);

        Model model = modelFactory.createModel(profile.model());
        Set<String> normalizedTools = profile.allowedTools().stream()
                .map(tool -> tool.toLowerCase(Locale.ROOT))
                .collect(Collectors.toSet());

        HarnessAgent.Builder builder = HarnessAgent.builder()
                .agentId(profile.employeeId())
                .name(profile.name())
                .description(profile.role())
                .sysPrompt(composeSystemPrompt(profile))
                .model(model)
                .workspace(workspacePath)
                .stateStore(stateStore)
                .maxIters(properties.llm().maxIters())
                .disableSubagents()
                .disableDynamicSubagents()
                .disableDynamicSkills()
                .disableToolsConfig()
                .disableTranscript();

        if (!normalizedTools.contains("shell")) {
            builder.disableShellTool();
        }
        if (!normalizedTools.contains("filesystem")) {
            builder.disableFilesystemTools();
        }
        if (!normalizedTools.contains("web")) {
            builder.disableWebTools();
        }
        if (!normalizedTools.contains("memory")) {
            builder.disableMemoryTools();
            builder.disableMemoryHooks();
        }

        if (profile.skills().isEmpty()) {
            builder.skillsEnabled(false);
        } else {
            builder.skillsEnabled(true);
            builder.enableSkills(profile.skills().toArray(String[]::new));
        }

        Optional<Hook> studioHook = studioLifecycle.messageHook();
        studioHook.ifPresent(builder::hook);

        HarnessAgent agent = builder.build();
        log.info(
                "Built HarnessAgent for employeeId={}, model={}, workspace={}",
                profile.employeeId(),
                model.getModelName(),
                workspacePath);
        return agent;
    }

    public Path resolveWorkspace(DigitalEmployeeProfile profile) {
        Objects.requireNonNull(profile, "profile must not be null");
        Path workspaceRoot =
                Path.of(properties.workspaceRoot()).toAbsolutePath().normalize();
        String configured = profile.workspaceDir();
        if (configured == null || configured.isBlank()) {
            return workspaceRoot
                    .resolve("employees")
                    .resolve(profile.employeeId())
                    .normalize();
        }
        Path candidate = Path.of(configured);
        if (candidate.isAbsolute()) {
            for (Path part : candidate) {
                if ("..".equals(part.toString())) {
                    throw new WakerException(
                            "WORKSPACE_PATH_INVALID",
                            "Absolute workspaceDir must not contain '..' segments: " + configured);
                }
            }
            return candidate.normalize();
        }
        Path resolved = workspaceRoot.resolve(candidate).normalize();
        if (!resolved.startsWith(workspaceRoot)) {
            throw new WakerException(
                    "WORKSPACE_PATH_TRAVERSAL", "Relative workspaceDir escapes workspaceRoot: " + configured);
        }
        return resolved;
    }

    public void evictAgent(String employeeId) {
        if (employeeId == null || employeeId.isBlank()) {
            return;
        }
        ManagedAgent removed = managedAgents.remove(employeeId.trim());
        if (removed != null) {
            closeQuietly(removed.agent(), employeeId.trim());
        }
    }

    public int cachedAgentCount() {
        return managedAgents.size();
    }

    @Override
    public void destroy() {
        close();
    }

    @Override
    public void close() {
        for (String employeeId : Set.copyOf(managedAgents.keySet())) {
            evictAgent(employeeId);
        }
    }

    private DigitalEmployeeProfile requireEnabledProfile(String employeeId) {
        if (employeeId == null || employeeId.isBlank()) {
            throw new WakerException("EMPLOYEE_NOT_FOUND", "employeeId must not be blank");
        }
        DigitalEmployeeProfile profile = employeeRegistry
                .findById(employeeId.trim())
                .orElseThrow(
                        () -> new WakerException("EMPLOYEE_NOT_FOUND", "Digital employee not found: " + employeeId));
        if (!profile.enabled()) {
            throw new WakerException("EMPLOYEE_DISABLED", "Digital employee is disabled: " + profile.employeeId());
        }
        return profile;
    }

    private static void ensureWorkspaceDirectory(Path workspacePath) {
        try {
            Files.createDirectories(workspacePath);
        } catch (IOException ex) {
            throw new WakerException(
                    "WORKSPACE_INIT_FAILED", "Failed to create employee workspace directory: " + workspacePath, ex);
        }
    }

    static String composeSystemPrompt(DigitalEmployeeProfile profile) {
        StringBuilder prompt = new StringBuilder();
        prompt.append("Identity: ")
                .append(profile.name())
                .append(" (id=")
                .append(profile.employeeId())
                .append(", role=")
                .append(profile.role())
                .append(")");
        if (!profile.systemPrompt().isBlank()) {
            prompt.append("\n\n").append(profile.systemPrompt());
        }
        return prompt.toString();
    }

    private static void closeQuietly(HarnessAgent agent, String employeeId) {
        try {
            agent.close();
        } catch (Exception ex) {
            log.warn("Error closing HarnessAgent for employeeId={}: {}", employeeId, ex.getMessage());
        }
    }

    private record ManagedAgent(DigitalEmployeeProfile profile, HarnessAgent agent) {}
}
