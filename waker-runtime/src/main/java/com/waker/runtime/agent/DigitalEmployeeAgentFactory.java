package com.waker.runtime.agent;

import com.waker.common.error.WakerException;
import com.waker.knowledge.tool.KnowledgeToolFactory;
import com.waker.knowledge.tool.WakerKnowledgeTools;
import com.waker.runtime.config.WakerRuntimeProperties;
import com.waker.runtime.employee.DigitalEmployeeProfile;
import com.waker.runtime.employee.DigitalEmployeeRegistry;
import com.waker.runtime.hitl.HitlToolApprovalHook;
import com.waker.runtime.llm.WakerLlmModelFactory;
import com.waker.runtime.mcp.McpClientManager;
import com.waker.runtime.mcp.McpServerConfig;
import com.waker.runtime.media.ImageGenerationClient;
import com.waker.runtime.media.ImageGenerationProperties;
import com.waker.runtime.media.ImageGenerationTool;
import com.waker.runtime.skills.SkillCatalog;
import com.waker.runtime.skills.SkillMetadata;
import com.waker.runtime.studio.AgentScopeStudioLifecycle;
import com.waker.sandbox.adapter.SandboxToolCapabilities;
import com.waker.sandbox.adapter.WakerSandboxToolkitFactory;
import io.agentscope.core.hook.Hook;
import io.agentscope.core.model.Model;
import io.agentscope.core.state.AgentStateStore;
import io.agentscope.core.tool.Toolkit;
import io.agentscope.harness.agent.HarnessAgent;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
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
    private final McpClientManager mcpClientManager;
    private final SkillCatalog skillCatalog;
    private final WakerSandboxToolkitFactory sandboxToolkitFactory;
    private final KnowledgeToolFactory knowledgeToolFactory;
    private final HitlToolApprovalHook hitlToolApprovalHook;
    private final ProjectContextProvider projectContextProvider;
    private final ThreadWorkspaceBridge threadWorkspaceBridge;
    private final ThreadGoalProvider threadGoalProvider;
    private final RunRecorder runRecorder;
    private final ImageGenerationProperties imageGenerationProperties;
    private final ImageGenerationClient imageGenerationClient;

    private final ConcurrentHashMap<String, ManagedAgent> managedAgents = new ConcurrentHashMap<>();
    private final ConcurrentHashMap<String, ReentrantLock> employeeLocks = new ConcurrentHashMap<>();

    public DigitalEmployeeAgentFactory(
            DigitalEmployeeRegistry employeeRegistry,
            WakerLlmModelFactory modelFactory,
            WakerRuntimeProperties properties,
            AgentStateStore stateStore,
            AgentScopeStudioLifecycle studioLifecycle) {
        this(employeeRegistry, modelFactory, properties, stateStore, studioLifecycle, null, null, null, null);
    }

    public DigitalEmployeeAgentFactory(
            DigitalEmployeeRegistry employeeRegistry,
            WakerLlmModelFactory modelFactory,
            WakerRuntimeProperties properties,
            AgentStateStore stateStore,
            AgentScopeStudioLifecycle studioLifecycle,
            McpClientManager mcpClientManager,
            SkillCatalog skillCatalog) {
        this(
                employeeRegistry,
                modelFactory,
                properties,
                stateStore,
                studioLifecycle,
                mcpClientManager,
                skillCatalog,
                null,
                null);
    }

    public DigitalEmployeeAgentFactory(
            DigitalEmployeeRegistry employeeRegistry,
            WakerLlmModelFactory modelFactory,
            WakerRuntimeProperties properties,
            AgentStateStore stateStore,
            AgentScopeStudioLifecycle studioLifecycle,
            McpClientManager mcpClientManager,
            SkillCatalog skillCatalog,
            WakerSandboxToolkitFactory sandboxToolkitFactory,
            KnowledgeToolFactory knowledgeToolFactory) {
        this(
                employeeRegistry,
                modelFactory,
                properties,
                stateStore,
                studioLifecycle,
                mcpClientManager,
                skillCatalog,
                sandboxToolkitFactory,
                knowledgeToolFactory,
                null);
    }

    public DigitalEmployeeAgentFactory(
            DigitalEmployeeRegistry employeeRegistry,
            WakerLlmModelFactory modelFactory,
            WakerRuntimeProperties properties,
            AgentStateStore stateStore,
            AgentScopeStudioLifecycle studioLifecycle,
            McpClientManager mcpClientManager,
            SkillCatalog skillCatalog,
            WakerSandboxToolkitFactory sandboxToolkitFactory,
            KnowledgeToolFactory knowledgeToolFactory,
            HitlToolApprovalHook hitlToolApprovalHook) {
        this(
                employeeRegistry,
                modelFactory,
                properties,
                stateStore,
                studioLifecycle,
                mcpClientManager,
                skillCatalog,
                sandboxToolkitFactory,
                knowledgeToolFactory,
                hitlToolApprovalHook,
                null,
                null);
    }

    public DigitalEmployeeAgentFactory(
            DigitalEmployeeRegistry employeeRegistry,
            WakerLlmModelFactory modelFactory,
            WakerRuntimeProperties properties,
            AgentStateStore stateStore,
            AgentScopeStudioLifecycle studioLifecycle,
            McpClientManager mcpClientManager,
            SkillCatalog skillCatalog,
            WakerSandboxToolkitFactory sandboxToolkitFactory,
            KnowledgeToolFactory knowledgeToolFactory,
            HitlToolApprovalHook hitlToolApprovalHook,
            ProjectContextProvider projectContextProvider,
            ThreadWorkspaceBridge threadWorkspaceBridge) {
        this(
                employeeRegistry,
                modelFactory,
                properties,
                stateStore,
                studioLifecycle,
                mcpClientManager,
                skillCatalog,
                sandboxToolkitFactory,
                knowledgeToolFactory,
                hitlToolApprovalHook,
                projectContextProvider,
                threadWorkspaceBridge,
                null);
    }

    public DigitalEmployeeAgentFactory(
            DigitalEmployeeRegistry employeeRegistry,
            WakerLlmModelFactory modelFactory,
            WakerRuntimeProperties properties,
            AgentStateStore stateStore,
            AgentScopeStudioLifecycle studioLifecycle,
            McpClientManager mcpClientManager,
            SkillCatalog skillCatalog,
            WakerSandboxToolkitFactory sandboxToolkitFactory,
            KnowledgeToolFactory knowledgeToolFactory,
            HitlToolApprovalHook hitlToolApprovalHook,
            ProjectContextProvider projectContextProvider,
            ThreadWorkspaceBridge threadWorkspaceBridge,
            ThreadGoalProvider threadGoalProvider) {
        this(
                employeeRegistry,
                modelFactory,
                properties,
                stateStore,
                studioLifecycle,
                mcpClientManager,
                skillCatalog,
                sandboxToolkitFactory,
                knowledgeToolFactory,
                hitlToolApprovalHook,
                projectContextProvider,
                threadWorkspaceBridge,
                threadGoalProvider,
                null);
    }

    public DigitalEmployeeAgentFactory(
            DigitalEmployeeRegistry employeeRegistry,
            WakerLlmModelFactory modelFactory,
            WakerRuntimeProperties properties,
            AgentStateStore stateStore,
            AgentScopeStudioLifecycle studioLifecycle,
            McpClientManager mcpClientManager,
            SkillCatalog skillCatalog,
            WakerSandboxToolkitFactory sandboxToolkitFactory,
            KnowledgeToolFactory knowledgeToolFactory,
            HitlToolApprovalHook hitlToolApprovalHook,
            ProjectContextProvider projectContextProvider,
            ThreadWorkspaceBridge threadWorkspaceBridge,
            ThreadGoalProvider threadGoalProvider,
            RunRecorder runRecorder) {
        this(
                employeeRegistry,
                modelFactory,
                properties,
                stateStore,
                studioLifecycle,
                mcpClientManager,
                skillCatalog,
                sandboxToolkitFactory,
                knowledgeToolFactory,
                hitlToolApprovalHook,
                projectContextProvider,
                threadWorkspaceBridge,
                threadGoalProvider,
                runRecorder,
                null,
                null);
    }

    public DigitalEmployeeAgentFactory(
            DigitalEmployeeRegistry employeeRegistry,
            WakerLlmModelFactory modelFactory,
            WakerRuntimeProperties properties,
            AgentStateStore stateStore,
            AgentScopeStudioLifecycle studioLifecycle,
            McpClientManager mcpClientManager,
            SkillCatalog skillCatalog,
            WakerSandboxToolkitFactory sandboxToolkitFactory,
            KnowledgeToolFactory knowledgeToolFactory,
            HitlToolApprovalHook hitlToolApprovalHook,
            ProjectContextProvider projectContextProvider,
            ThreadWorkspaceBridge threadWorkspaceBridge,
            ThreadGoalProvider threadGoalProvider,
            RunRecorder runRecorder,
            ImageGenerationProperties imageGenerationProperties,
            ImageGenerationClient imageGenerationClient) {
        this.employeeRegistry = Objects.requireNonNull(employeeRegistry, "employeeRegistry must not be null");
        this.modelFactory = Objects.requireNonNull(modelFactory, "modelFactory must not be null");
        this.properties = Objects.requireNonNull(properties, "properties must not be null");
        this.stateStore = Objects.requireNonNull(stateStore, "stateStore must not be null");
        this.studioLifecycle = Objects.requireNonNull(studioLifecycle, "studioLifecycle must not be null");
        this.mcpClientManager = mcpClientManager;
        this.skillCatalog = skillCatalog;
        this.sandboxToolkitFactory = sandboxToolkitFactory;
        this.knowledgeToolFactory = knowledgeToolFactory;
        this.hitlToolApprovalHook = hitlToolApprovalHook;
        this.projectContextProvider = projectContextProvider;
        this.threadWorkspaceBridge = threadWorkspaceBridge;
        this.threadGoalProvider = threadGoalProvider;
        this.runRecorder = runRecorder;
        this.imageGenerationProperties = imageGenerationProperties;
        this.imageGenerationClient = imageGenerationClient;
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
        ManagedAgent previousToClose = null;
        try {
            DigitalEmployeeProfile latest = requireEnabledProfile(profile.employeeId());
            ManagedAgent current = managedAgents.get(latest.employeeId());
            if (current != null && current.profile().equals(latest)) {
                return current.agent();
            }
            List<McpClientManager.RegisteredMcpBinding> mcpBindings = new ArrayList<>();
            HarnessAgent created = createAgentInternal(latest, mcpBindings);
            ManagedAgent replaced =
                    managedAgents.put(latest.employeeId(), new ManagedAgent(latest, created, List.copyOf(mcpBindings)));
            if (replaced != null) {
                previousToClose = replaced;
            }
            return created;
        } finally {
            lock.unlock();
            if (previousToClose != null) {
                closeManagedQuietly(previousToClose, profile.employeeId());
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
        return createAgentInternal(profile, new ArrayList<>());
    }

    private HarnessAgent createAgentInternal(
            DigitalEmployeeProfile profile, List<McpClientManager.RegisteredMcpBinding> acquiredMcpBindings) {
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

        try {
            Toolkit customToolkit = null;
            String skillPromptIndex = "";
            if (skillCatalog != null && !profile.skills().isEmpty()) {
                List<SkillMetadata> authorizedSkills = skillCatalog.listEnabled(profile.skills());
                if (!authorizedSkills.isEmpty()) {
                    skillPromptIndex = skillCatalog.buildPromptIndex(profile.skills());
                    customToolkit = new Toolkit();
                    customToolkit.registerTool(skillCatalog.progressiveTools(profile.skills()));
                }
            }

            if (mcpClientManager != null && !profile.allowedTools().isEmpty()) {
                for (McpServerConfig server : mcpClientManager.listServers()) {
                    if (!server.enabled()) {
                        continue;
                    }
                    if (server.scope() == McpServerConfig.Scope.PERSONAL
                            && server.ownerUserId() != null
                            && !server.ownerUserId().equals(profile.employeeId())) {
                        continue;
                    }
                    if (!McpClientManager.hasAnyServerAuthorization(server.name(), profile.allowedTools())) {
                        continue;
                    }
                    if (customToolkit == null) {
                        customToolkit = new Toolkit();
                    }
                    McpClientManager.RegisteredMcpBinding binding = mcpClientManager.registerTools(
                            customToolkit,
                            server.name(),
                            profile.employeeId(),
                            "employee:" + profile.employeeId(),
                            profile.allowedTools());
                    if (binding.handle() != null) {
                        acquiredMcpBindings.add(binding);
                    }
                }
            }

            SandboxToolCapabilities sandboxCaps = SandboxToolCapabilities.fromAllowedTools(profile.allowedTools());
            boolean useWakerSandboxFs = sandboxToolkitFactory != null && sandboxCaps.filesystem();
            boolean useWakerSandboxShell = sandboxToolkitFactory != null && sandboxCaps.shell();
            boolean useWakerSandboxWeb = sandboxToolkitFactory != null && sandboxCaps.web();
            if (useWakerSandboxFs || useWakerSandboxShell || useWakerSandboxWeb) {
                if (customToolkit == null) {
                    customToolkit = new Toolkit();
                }
                sandboxToolkitFactory.registerTools(customToolkit, profile.employeeId(), sandboxCaps);
            }

            boolean allowKnowledge = normalizedTools.contains("knowledge");
            boolean allowMemory = normalizedTools.contains("memory");
            boolean useWakerMemory = knowledgeToolFactory != null && allowMemory;
            if (knowledgeToolFactory != null && (allowKnowledge || allowMemory)) {
                if (customToolkit == null) {
                    customToolkit = new Toolkit();
                }
                WakerKnowledgeTools knowledgeTools =
                        knowledgeToolFactory.createBoundTools(null, profile.employeeId(), null, null, null, null);
                Set<String> disabledKnowledgeTools = new java.util.HashSet<>();
                if (!allowKnowledge) {
                    disabledKnowledgeTools.add("knowledge_search");
                }
                if (!allowMemory) {
                    disabledKnowledgeTools.add("memory_search");
                    disabledKnowledgeTools.add("memory_save");
                    disabledKnowledgeTools.add("memory_promote");
                }
                if (disabledKnowledgeTools.isEmpty()) {
                    customToolkit.registerTool(knowledgeTools);
                } else {
                    Toolkit staging = new Toolkit();
                    staging.registerTool(knowledgeTools);
                    for (String toolName : staging.getToolNames()) {
                        if (!disabledKnowledgeTools.contains(toolName)) {
                            customToolkit.registerAgentTool(staging.getTool(toolName));
                        }
                    }
                }
            }

            Path effectiveSandboxWorkspace = resolveSandboxWorkspace(profile, workspacePath);
            boolean allowMedia = normalizedTools.contains("media") || normalizedTools.contains("generate_image");
            if (allowMedia && imageGenerationProperties != null && imageGenerationClient != null) {
                if (customToolkit == null) {
                    customToolkit = new Toolkit();
                }
                customToolkit.registerTool(new ImageGenerationTool(
                        imageGenerationProperties, imageGenerationClient, effectiveSandboxWorkspace));
            }

            int effectiveMaxIters = profile.maxSteps() > 0
                    ? profile.maxSteps()
                    : properties.llm().maxIters();
            HarnessAgent.Builder builder = HarnessAgent.builder()
                    .agentId(profile.employeeId())
                    .name(profile.name())
                    .description(profile.role())
                    .sysPrompt(composeSystemPrompt(profile, skillPromptIndex))
                    .model(model)
                    .workspace(workspacePath)
                    .stateStore(stateStore)
                    .maxIters(effectiveMaxIters)
                    .disableSubagents()
                    .disableDynamicSubagents()
                    .disableDynamicSkills()
                    .disableToolsConfig()
                    .disableTranscript();

            if (customToolkit != null) {
                builder.toolkit(customToolkit);
            }

            if (useWakerSandboxShell || (!normalizedTools.contains("shell") && !normalizedTools.contains("bash"))) {
                builder.disableShellTool();
            }
            if (useWakerSandboxFs || !normalizedTools.contains("filesystem")) {
                builder.disableFilesystemTools();
            }
            if (useWakerSandboxWeb || !normalizedTools.contains("web")) {
                builder.disableWebTools();
            }
            // Waker manages long-term memory exclusively via DeerMemService (WakerKnowledgeTools),
            // never via AgentScope's workspace-wide built-in memory hooks (which would leak across sessions).
            builder.disableMemoryTools();
            builder.disableMemoryHooks();

            if (profile.skills().isEmpty()) {
                builder.skillsEnabled(false);
            } else {
                builder.skillsEnabled(true);
                builder.enableSkills(profile.skills().toArray(String[]::new));
            }

            Optional<Hook> studioHook = studioLifecycle.messageHook();
            studioHook.ifPresent(builder::hook);
            if (hitlToolApprovalHook != null) {
                builder.hook(hitlToolApprovalHook.boundToEmployee(profile.employeeId()));
            }
            boolean hasSandboxTools = useWakerSandboxFs
                    || useWakerSandboxShell
                    || allowMedia
                    || normalizedTools.contains("filesystem")
                    || normalizedTools.contains("shell")
                    || normalizedTools.contains("bash");
            builder.hook(new WakerSessionContextHook(
                    profile.employeeId(),
                    effectiveSandboxWorkspace,
                    hasSandboxTools,
                    projectContextProvider,
                    threadWorkspaceBridge,
                    threadGoalProvider,
                    runRecorder,
                    model.getModelName()));

            HarnessAgent agent = builder.build();
            log.info(
                    "Built HarnessAgent for employeeId={}, model={}, workspace={}",
                    profile.employeeId(),
                    model.getModelName(),
                    workspacePath);
            return agent;
        } catch (RuntimeException | Error ex) {
            releaseBindingsQuietly(acquiredMcpBindings, profile.employeeId());
            throw ex;
        }
    }

    private Path resolveSandboxWorkspace(DigitalEmployeeProfile profile, Path fallbackWorkspace) {
        if (sandboxToolkitFactory != null && sandboxToolkitFactory.sandboxManager() != null) {
            return sandboxToolkitFactory.sandboxManager().resolveWorkspaceDir(profile.employeeId());
        }
        return fallbackWorkspace;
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
            Path normalizedAbsolute = candidate.normalize();
            if (!normalizedAbsolute.startsWith(workspaceRoot)) {
                throw new WakerException(
                        "WORKSPACE_PATH_TRAVERSAL", "Absolute workspaceDir escapes workspaceRoot: " + configured);
            }
            return normalizedAbsolute;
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
            closeManagedQuietly(removed, employeeId.trim());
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
        return composeSystemPrompt(profile, "");
    }

    static String composeSystemPrompt(DigitalEmployeeProfile profile, String skillPromptIndex) {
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
        if (skillPromptIndex != null && !skillPromptIndex.isBlank()) {
            prompt.append("\n\n").append(skillPromptIndex.stripTrailing());
        }
        return prompt.toString();
    }

    private static void closeManagedQuietly(ManagedAgent managed, String employeeId) {
        try {
            managed.agent().close();
        } catch (Exception ex) {
            log.warn("Error closing HarnessAgent for employeeId={}: {}", employeeId, ex.getMessage());
        } finally {
            releaseBindingsQuietly(managed.mcpBindings(), employeeId);
        }
    }

    private static void releaseBindingsQuietly(
            List<McpClientManager.RegisteredMcpBinding> bindings, String employeeId) {
        if (bindings == null) {
            return;
        }
        for (McpClientManager.RegisteredMcpBinding binding : bindings) {
            try {
                binding.close();
            } catch (Exception ex) {
                log.warn(
                        "Error releasing MCP lease for employeeId={}, server={}: {}",
                        employeeId,
                        binding.serverName(),
                        ex.getMessage());
            }
        }
    }

    private record ManagedAgent(
            DigitalEmployeeProfile profile,
            HarnessAgent agent,
            List<McpClientManager.RegisteredMcpBinding> mcpBindings) {}
}
