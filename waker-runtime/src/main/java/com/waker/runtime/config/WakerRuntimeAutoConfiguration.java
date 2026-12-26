package com.waker.runtime.config;

import com.waker.common.limiter.PriorityLlmLimiter;
import com.waker.knowledge.config.WakerKnowledgeAutoConfiguration;
import com.waker.knowledge.tool.KnowledgeToolFactory;
import com.waker.runtime.agent.DigitalEmployeeAgentFactory;
import com.waker.runtime.agent.ProjectContextProvider;
import com.waker.runtime.agent.RunRecorder;
import com.waker.runtime.agent.ThreadGoalProvider;
import com.waker.runtime.agent.ThreadWorkspaceBridge;
import com.waker.runtime.agui.DigitalEmployeeAguiRegistrar;
import com.waker.runtime.cluster.ClusterLeaseCoordinator;
import com.waker.runtime.cluster.LocalClusterLeaseCoordinator;
import com.waker.runtime.cluster.RedisClusterLeaseCoordinator;
import com.waker.runtime.employee.DigitalEmployeeRegistry;
import com.waker.runtime.employee.InMemoryDigitalEmployeeRegistry;
import com.waker.runtime.employee.PersistentDigitalEmployeeRegistry;
import com.waker.runtime.hitl.HitlExecutionService;
import com.waker.runtime.hitl.HitlToolApprovalHook;
import com.waker.runtime.hitl.ToolApprovalPolicy;
import com.waker.runtime.llm.DefaultWakerLlmModelFactory;
import com.waker.runtime.llm.LlmMetricsRecorder;
import com.waker.runtime.llm.LlmRequestBodySanitizer;
import com.waker.runtime.llm.SanitizingHttpTransport;
import com.waker.runtime.llm.WakerLlmModelFactory;
import com.waker.runtime.mcp.McpClientManager;
import com.waker.runtime.mcp.McpOAuthTokenStore;
import com.waker.runtime.mcp.McpServerConfig;
import com.waker.runtime.mcp.McpTaskLeaseManager;
import com.waker.runtime.media.HttpImageGenerationClient;
import com.waker.runtime.media.ImageGenerationClient;
import com.waker.runtime.media.ImageGenerationProperties;
import com.waker.runtime.skills.SkillCatalog;
import com.waker.runtime.skills.SkillInstaller;
import com.waker.runtime.skills.SkillMutationService;
import com.waker.runtime.state.RedisAgentStateStore;
import com.waker.runtime.state.SpringDataRedisStateClient;
import com.waker.runtime.studio.AgentScopeStudioLifecycle;
import com.waker.runtime.team.EmployeeTeamOrchestrator;
import com.waker.runtime.team.IndependentReviewerSelector;
import com.waker.sandbox.DwsUserProfileEnvProvider;
import com.waker.sandbox.SandboxEnvProvider;
import com.waker.sandbox.SandboxManager;
import com.waker.sandbox.SandboxProperties;
import com.waker.sandbox.adapter.WakerSandboxToolkitFactory;
import com.waker.sandbox.tools.UrlSafetyValidator;
import com.waker.sandbox.tools.WebTools;
import com.waker.sandbox.tools.WorkspaceChangeTracker;
import com.waker.storage.approval.InMemoryToolApprovalRepository;
import com.waker.storage.approval.ToolApprovalRepository;
import com.waker.storage.config.WakerStorageAutoConfiguration;
import com.waker.storage.employee.DigitalEmployeeRepository;
import io.agentscope.core.model.transport.HttpTransport;
import io.agentscope.core.model.transport.OkHttpTransport;
import io.agentscope.core.state.AgentStateStore;
import io.agentscope.core.state.InMemoryAgentStateStore;
import io.agentscope.core.state.JsonFileAgentStateStore;
import io.agentscope.spring.boot.agui.common.AguiAgentRegistryAutoConfiguration;
import io.micrometer.core.instrument.MeterRegistry;
import java.nio.file.Path;
import java.time.Clock;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.boot.autoconfigure.AutoConfiguration;
import org.springframework.boot.autoconfigure.condition.ConditionalOnBean;
import org.springframework.boot.autoconfigure.condition.ConditionalOnMissingBean;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.core.env.Environment;
import org.springframework.data.redis.core.StringRedisTemplate;

/**
 * Auto-configuration wiring Waker's LiteLLM-compatible model pipeline, priority concurrency limiter,
 * configurable {@link AgentStateStore} ({@code memory} | {@code redis} | {@code file}),
 * persistent or in-memory {@link DigitalEmployeeRegistry}, {@link DigitalEmployeeAgentFactory},
 * optional AgentScope Studio lifecycle, and AG-UI agent registration.
 */
@AutoConfiguration(
        before = AguiAgentRegistryAutoConfiguration.class,
        after = {WakerStorageAutoConfiguration.class, WakerKnowledgeAutoConfiguration.class},
        afterName = "org.springframework.boot.autoconfigure.data.redis.RedisAutoConfiguration")
@EnableConfigurationProperties(WakerRuntimeProperties.class)
public class WakerRuntimeAutoConfiguration {

    @Bean
    @ConditionalOnMissingBean
    public PriorityLlmLimiter priorityLlmLimiter(WakerRuntimeProperties properties) {
        return new PriorityLlmLimiter(properties.maxConcurrentLlmCalls());
    }

    @Bean
    @ConditionalOnMissingBean
    public LlmRequestBodySanitizer llmRequestBodySanitizer(WakerRuntimeProperties properties) {
        return new LlmRequestBodySanitizer(properties.llm().isStripReasoningEffort());
    }

    @Bean
    @ConditionalOnMissingBean
    public LlmMetricsRecorder llmMetricsRecorder(
            PriorityLlmLimiter limiter, ObjectProvider<MeterRegistry> meterRegistryProvider) {
        return new LlmMetricsRecorder(limiter, meterRegistryProvider.getIfAvailable());
    }

    @Bean(destroyMethod = "close")
    @ConditionalOnMissingBean(name = "wakerLlmHttpTransport")
    public HttpTransport wakerLlmHttpTransport(LlmRequestBodySanitizer sanitizer) {
        return new SanitizingHttpTransport(OkHttpTransport.builder().build(), sanitizer);
    }

    @Bean
    @ConditionalOnMissingBean(WakerLlmModelFactory.class)
    public WakerLlmModelFactory wakerLlmModelFactory(
            WakerRuntimeProperties properties,
            PriorityLlmLimiter limiter,
            HttpTransport wakerLlmHttpTransport,
            LlmMetricsRecorder metricsRecorder) {
        return new DefaultWakerLlmModelFactory(properties, limiter, wakerLlmHttpTransport, metricsRecorder);
    }

    @Bean
    @ConditionalOnMissingBean
    public AgentScopeStudioLifecycle agentScopeStudioLifecycle(WakerRuntimeProperties properties) {
        return new AgentScopeStudioLifecycle(properties.studio());
    }

    @Bean
    @ConditionalOnMissingBean(AgentStateStore.class)
    public AgentStateStore agentStateStore(
            WakerRuntimeProperties properties, ObjectProvider<StringRedisTemplate> redisTemplateProvider) {
        WakerRuntimeProperties.StateStoreProperties storeProps = properties.stateStore();
        String type = storeProps.type().toLowerCase(Locale.ROOT);
        return switch (type) {
            case "memory" -> new InMemoryAgentStateStore();
            case "file" -> new JsonFileAgentStateStore(
                    Path.of(storeProps.fileRoot()).toAbsolutePath().normalize());
            case "redis" -> {
                StringRedisTemplate redisTemplate = redisTemplateProvider.getIfAvailable();
                if (redisTemplate == null) {
                    throw new IllegalStateException(
                            "waker.runtime.state-store.type=redis requires a configured StringRedisTemplate "
                                    + "(configure spring.data.redis.* and enable RedisAutoConfiguration)");
                }
                yield new RedisAgentStateStore(
                        new SpringDataRedisStateClient(redisTemplate, storeProps.keyPrefix()), storeProps.ttlSeconds());
            }
            default -> throw new IllegalArgumentException("Unsupported waker.runtime.state-store.type: "
                    + storeProps.type() + " (supported values: memory, redis, file)");
        };
    }

    @Bean
    @ConditionalOnMissingBean(ClusterLeaseCoordinator.class)
    public ClusterLeaseCoordinator clusterLeaseCoordinator(
            WakerRuntimeProperties properties,
            Environment environment,
            ObjectProvider<StringRedisTemplate> redisTemplateProvider) {
        String explicitMode = environment
                .getProperty("waker.cluster.coordination-mode", "")
                .trim()
                .toLowerCase(Locale.ROOT);
        String stateType = properties.stateStore().type().trim().toLowerCase(Locale.ROOT);
        boolean useRedis = "redis".equals(explicitMode) || (explicitMode.isEmpty() && "redis".equals(stateType));
        if (useRedis) {
            StringRedisTemplate redisTemplate = redisTemplateProvider.getIfAvailable();
            if (redisTemplate != null) {
                String leasePrefix = environment.getProperty("waker.cluster.lease-key-prefix", "waker:cluster:lease");
                return new RedisClusterLeaseCoordinator(redisTemplate, leasePrefix);
            }
        }
        return new LocalClusterLeaseCoordinator();
    }

    @Configuration(proxyBeanMethods = false)
    @ConditionalOnBean(DigitalEmployeeRepository.class)
    static class PersistentDigitalEmployeeRegistryConfiguration {

        @Bean
        @ConditionalOnMissingBean(DigitalEmployeeRegistry.class)
        DigitalEmployeeRegistry persistentDigitalEmployeeRegistry(DigitalEmployeeRepository repository) {
            return new PersistentDigitalEmployeeRegistry(repository);
        }
    }

    @Configuration(proxyBeanMethods = false)
    @ConditionalOnMissingBean(DigitalEmployeeRepository.class)
    static class InMemoryDigitalEmployeeRegistryConfiguration {

        @Bean
        @ConditionalOnMissingBean(DigitalEmployeeRegistry.class)
        DigitalEmployeeRegistry inMemoryDigitalEmployeeRegistry() {
            return new InMemoryDigitalEmployeeRegistry();
        }
    }

    @Bean
    @ConditionalOnMissingBean
    public McpOAuthTokenStore mcpOAuthTokenStore() {
        return new McpOAuthTokenStore();
    }

    @Bean
    @ConditionalOnMissingBean
    public McpTaskLeaseManager mcpTaskLeaseManager(WakerRuntimeProperties properties) {
        return new McpTaskLeaseManager(
                Clock.systemUTC(), Duration.ofSeconds(properties.mcp().leaseTtlSeconds()));
    }

    @Bean(destroyMethod = "close")
    @ConditionalOnMissingBean
    public McpClientManager mcpClientManager(
            WakerRuntimeProperties properties, McpOAuthTokenStore tokenStore, McpTaskLeaseManager leaseManager) {
        WakerRuntimeProperties.McpProperties mcpProps = properties.mcp();
        McpClientManager manager = new McpClientManager(
                tokenStore,
                leaseManager,
                new McpClientManager.AgentScopeMcpClientFactory(System::getenv),
                McpOAuthTokenStore.HttpOAuthTokenRefresher.createDefault(),
                System::getenv,
                Clock.systemUTC(),
                Duration.ofSeconds(mcpProps.leaseTtlSeconds()),
                Duration.ofSeconds(mcpProps.idleEvictSeconds()));
        if (mcpProps.isEnabled()) {
            for (Map.Entry<String, WakerRuntimeProperties.McpServerProperties> entry :
                    mcpProps.servers().entrySet()) {
                if (entry.getKey() != null && entry.getValue() != null) {
                    McpServerConfig config = entry.getValue().toMcpServerConfig(entry.getKey(), mcpProps);
                    manager.registerServer(config);
                }
            }
        }
        return manager;
    }

    @Bean
    @ConditionalOnMissingBean
    public SkillCatalog skillCatalog(WakerRuntimeProperties properties) {
        WakerRuntimeProperties.SkillsProperties skillsProps = properties.skills();
        if (!skillsProps.isEnabled()) {
            return SkillCatalog.empty();
        }
        List<SkillCatalog.SkillRoot> roots = new ArrayList<>();
        if (skillsProps.builtinRoot() != null) {
            roots.add(new SkillCatalog.SkillRoot("builtin", Path.of(skillsProps.builtinRoot())));
        }
        if (skillsProps.sharedRoot() != null) {
            roots.add(new SkillCatalog.SkillRoot("shared", Path.of(skillsProps.sharedRoot())));
        }
        if (skillsProps.employeesRoot() != null) {
            roots.add(new SkillCatalog.SkillRoot("employees", Path.of(skillsProps.employeesRoot())));
        }
        return SkillCatalog.fromRoots(roots);
    }

    @Bean
    @ConditionalOnMissingBean
    public SkillInstaller skillInstaller(WakerRuntimeProperties properties) {
        return new SkillInstaller(properties.skills().toArchiveLimits());
    }

    @Bean
    @ConditionalOnMissingBean
    public SkillMutationService skillMutationService(
            WakerRuntimeProperties properties, SkillInstaller skillInstaller, SkillCatalog skillCatalog) {
        Path sharedRoot =
                Path.of(properties.skills().sharedRoot()).toAbsolutePath().normalize();
        return new SkillMutationService(sharedRoot, skillInstaller, skillCatalog);
    }

    @Bean
    @ConditionalOnMissingBean
    public SandboxProperties sandboxProperties(WakerRuntimeProperties properties) {
        return properties.sandbox().toSandboxProperties(properties.workspaceRoot());
    }

    @Bean(destroyMethod = "close")
    @ConditionalOnMissingBean
    public SandboxManager sandboxManager(SandboxProperties sandboxProperties) {
        return new SandboxManager(sandboxProperties);
    }

    @Bean
    @ConditionalOnMissingBean(DwsUserProfileEnvProvider.class)
    public DwsUserProfileEnvProvider dwsUserProfileEnvProvider(WakerRuntimeProperties properties) {
        String configured = System.getenv("WAKER_DWS_PROFILES_ROOT");
        Path profilesRoot = (configured != null && !configured.isBlank())
                ? Path.of(configured.trim()).toAbsolutePath().normalize()
                : Path.of(properties.workspaceRoot())
                        .toAbsolutePath()
                        .normalize()
                        .resolve("dws-profiles");
        return new DwsUserProfileEnvProvider(profilesRoot);
    }

    @Bean
    @ConditionalOnProperty(
            prefix = "waker.runtime.sandbox",
            name = "enabled",
            havingValue = "true",
            matchIfMissing = true)
    @ConditionalOnMissingBean
    public WakerSandboxToolkitFactory wakerSandboxToolkitFactory(
            SandboxManager sandboxManager, ObjectProvider<SandboxEnvProvider> envProvider) {
        return new WakerSandboxToolkitFactory(
                sandboxManager,
                new WebTools(new UrlSafetyValidator()),
                new WorkspaceChangeTracker(),
                envProvider.getIfAvailable(() -> SandboxEnvProvider.NOOP));
    }

    @Bean
    @ConditionalOnMissingBean(ToolApprovalRepository.class)
    public ToolApprovalRepository inMemoryToolApprovalRepositoryFallback() {
        return new InMemoryToolApprovalRepository();
    }

    @Bean
    @ConditionalOnMissingBean
    public ToolApprovalPolicy toolApprovalPolicy() {
        return new ToolApprovalPolicy();
    }

    @Bean
    @ConditionalOnMissingBean
    public HitlToolApprovalHook hitlToolApprovalHook(
            ToolApprovalRepository toolApprovalRepository,
            ToolApprovalPolicy toolApprovalPolicy,
            ObjectProvider<DigitalEmployeeRepository> employeeRepositoryProvider,
            ObjectProvider<DigitalEmployeeRegistry> employeeRegistryProvider) {
        return new HitlToolApprovalHook(
                toolApprovalRepository,
                toolApprovalPolicy,
                employeeRepositoryProvider.getIfAvailable(),
                employeeRegistryProvider.getIfAvailable(),
                Duration.ofHours(1));
    }

    @Bean
    @ConditionalOnMissingBean(ImageGenerationProperties.class)
    public ImageGenerationProperties imageGenerationProperties(Environment environment) {
        boolean enabled =
                environment.getProperty("waker.runtime.image-generation.enabled", Boolean.class, Boolean.TRUE);
        String provider = environment.getProperty(
                "waker.runtime.image-generation.provider", ImageGenerationProperties.DEFAULT_PROVIDER);
        String baseUrl = environment.getProperty("waker.runtime.image-generation.base-url", "");
        String apiKey = environment.getProperty("waker.runtime.image-generation.api-key", "");
        String model = environment.getProperty(
                "waker.runtime.image-generation.model", ImageGenerationProperties.DEFAULT_MODEL);
        String defaultSize = environment.getProperty(
                "waker.runtime.image-generation.default-size", ImageGenerationProperties.DEFAULT_SIZE);
        int timeoutSeconds = environment.getProperty(
                "waker.runtime.image-generation.timeout-seconds",
                Integer.class,
                ImageGenerationProperties.DEFAULT_TIMEOUT_SECONDS);
        return new ImageGenerationProperties(enabled, provider, baseUrl, apiKey, model, defaultSize, timeoutSeconds);
    }

    @Bean
    @ConditionalOnMissingBean(ImageGenerationClient.class)
    public ImageGenerationClient imageGenerationClient() {
        return new HttpImageGenerationClient();
    }

    @Bean
    @ConditionalOnMissingBean
    public DigitalEmployeeAgentFactory digitalEmployeeAgentFactory(
            DigitalEmployeeRegistry employeeRegistry,
            WakerLlmModelFactory modelFactory,
            WakerRuntimeProperties properties,
            AgentStateStore agentStateStore,
            AgentScopeStudioLifecycle studioLifecycle,
            ObjectProvider<McpClientManager> mcpClientManagerProvider,
            ObjectProvider<SkillCatalog> skillCatalogProvider,
            ObjectProvider<WakerSandboxToolkitFactory> sandboxToolkitFactoryProvider,
            ObjectProvider<KnowledgeToolFactory> knowledgeToolFactoryProvider,
            ObjectProvider<HitlToolApprovalHook> hitlToolApprovalHookProvider,
            ObjectProvider<ProjectContextProvider> projectContextProvider,
            ObjectProvider<ThreadWorkspaceBridge> threadWorkspaceBridgeProvider,
            ObjectProvider<ThreadGoalProvider> threadGoalProvider,
            ObjectProvider<RunRecorder> runRecorderProvider,
            ObjectProvider<ImageGenerationProperties> imageGenerationPropertiesProvider,
            ObjectProvider<ImageGenerationClient> imageGenerationClientProvider) {
        return new DigitalEmployeeAgentFactory(
                employeeRegistry,
                modelFactory,
                properties,
                agentStateStore,
                studioLifecycle,
                mcpClientManagerProvider.getIfAvailable(),
                skillCatalogProvider.getIfAvailable(),
                sandboxToolkitFactoryProvider.getIfAvailable(),
                knowledgeToolFactoryProvider.getIfAvailable(),
                hitlToolApprovalHookProvider.getIfAvailable(),
                projectContextProvider.getIfAvailable(),
                threadWorkspaceBridgeProvider.getIfAvailable(),
                threadGoalProvider.getIfAvailable(),
                runRecorderProvider.getIfAvailable(),
                imageGenerationPropertiesProvider.getIfAvailable(),
                imageGenerationClientProvider.getIfAvailable());
    }

    @Bean
    @ConditionalOnMissingBean
    public HitlExecutionService hitlExecutionService(
            DigitalEmployeeAgentFactory agentFactory,
            ToolApprovalRepository toolApprovalRepository,
            ObjectProvider<RunRecorder> runRecorderProvider,
            ObjectProvider<AgentStateStore> agentStateStoreProvider) {
        return new HitlExecutionService(
                agentFactory,
                toolApprovalRepository,
                runRecorderProvider.getIfAvailable(),
                agentStateStoreProvider.getIfAvailable());
    }

    @Bean
    @ConditionalOnMissingBean
    public IndependentReviewerSelector independentReviewerSelector(DigitalEmployeeRegistry employeeRegistry) {
        return new IndependentReviewerSelector(employeeRegistry);
    }

    @Bean(destroyMethod = "close")
    @ConditionalOnMissingBean
    public EmployeeTeamOrchestrator employeeTeamOrchestrator(
            DigitalEmployeeRegistry employeeRegistry,
            DigitalEmployeeAgentFactory agentFactory,
            IndependentReviewerSelector independentReviewerSelector) {
        return new EmployeeTeamOrchestrator(employeeRegistry, agentFactory, independentReviewerSelector);
    }

    @Bean
    @ConditionalOnMissingBean
    public DigitalEmployeeAguiRegistrar digitalEmployeeAguiRegistrar(
            DigitalEmployeeRegistry employeeRegistry, DigitalEmployeeAgentFactory agentFactory) {
        return new DigitalEmployeeAguiRegistrar(employeeRegistry, agentFactory);
    }
}
