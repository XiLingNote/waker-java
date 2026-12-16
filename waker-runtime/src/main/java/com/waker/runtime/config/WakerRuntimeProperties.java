package com.waker.runtime.config;

import com.waker.runtime.mcp.McpServerConfig;
import com.waker.runtime.skills.SkillInstaller;
import com.waker.sandbox.SandboxProperties;
import java.nio.file.Path;
import java.time.Duration;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.boot.context.properties.bind.ConstructorBinding;

/**
 * Strongly typed configuration properties for Waker AgentScope runtime.
 */
@ConfigurationProperties(prefix = "waker.runtime")
public record WakerRuntimeProperties(
        String workspaceRoot,
        String defaultModel,
        int maxConcurrentLlmCalls,
        LlmProperties llm,
        StudioProperties studio,
        StateStoreProperties stateStore,
        McpProperties mcp,
        SkillsProperties skills,
        SandboxConfigProperties sandbox) {

    @ConstructorBinding
    public WakerRuntimeProperties {
        if (workspaceRoot == null || workspaceRoot.isBlank()) {
            workspaceRoot = ".waker/workspace";
        }
        if (defaultModel == null || defaultModel.isBlank()) {
            defaultModel = "gpt-4o-mini";
        }
        if (maxConcurrentLlmCalls < 1) {
            maxConcurrentLlmCalls = 2;
        }
        if (llm == null) {
            llm = LlmProperties.defaults();
        }
        if (studio == null) {
            studio = StudioProperties.defaults();
        }
        if (stateStore == null) {
            stateStore = StateStoreProperties.defaults();
        }
        if (mcp == null) {
            mcp = McpProperties.defaults();
        }
        if (skills == null) {
            skills = SkillsProperties.defaults();
        }
        if (sandbox == null) {
            sandbox = SandboxConfigProperties.defaults();
        }
    }

    public WakerRuntimeProperties(String workspaceRoot, String defaultModel, int maxConcurrentLlmCalls) {
        this(
                workspaceRoot,
                defaultModel,
                maxConcurrentLlmCalls,
                LlmProperties.defaults(),
                StudioProperties.defaults(),
                StateStoreProperties.defaults(),
                McpProperties.defaults(),
                SkillsProperties.defaults(),
                SandboxConfigProperties.defaults());
    }

    public WakerRuntimeProperties(
            String workspaceRoot,
            String defaultModel,
            int maxConcurrentLlmCalls,
            LlmProperties llm,
            StudioProperties studio) {
        this(
                workspaceRoot,
                defaultModel,
                maxConcurrentLlmCalls,
                llm,
                studio,
                StateStoreProperties.defaults(),
                McpProperties.defaults(),
                SkillsProperties.defaults(),
                SandboxConfigProperties.defaults());
    }

    public WakerRuntimeProperties(
            String workspaceRoot,
            String defaultModel,
            int maxConcurrentLlmCalls,
            LlmProperties llm,
            StudioProperties studio,
            StateStoreProperties stateStore) {
        this(
                workspaceRoot,
                defaultModel,
                maxConcurrentLlmCalls,
                llm,
                studio,
                stateStore,
                McpProperties.defaults(),
                SkillsProperties.defaults(),
                SandboxConfigProperties.defaults());
    }

    public WakerRuntimeProperties(
            String workspaceRoot,
            String defaultModel,
            int maxConcurrentLlmCalls,
            LlmProperties llm,
            StudioProperties studio,
            StateStoreProperties stateStore,
            McpProperties mcp,
            SkillsProperties skills) {
        this(
                workspaceRoot,
                defaultModel,
                maxConcurrentLlmCalls,
                llm,
                studio,
                stateStore,
                mcp,
                skills,
                SandboxConfigProperties.defaults());
    }

    public static WakerRuntimeProperties defaults() {
        return new WakerRuntimeProperties(
                ".waker/workspace",
                "gpt-4o-mini",
                2,
                LlmProperties.defaults(),
                StudioProperties.defaults(),
                StateStoreProperties.defaults(),
                McpProperties.defaults(),
                SkillsProperties.defaults(),
                SandboxConfigProperties.defaults());
    }

    /**
     * LiteLLM / OpenAI-compatible gateway configuration.
     */
    public record LlmProperties(
            String baseUrl,
            String apiKey,
            String endpointPath,
            Boolean stripReasoningEffort,
            long acquireTimeoutMillis,
            Boolean stream,
            int maxIters,
            int maxAttempts,
            long retryInitialBackoffMillis,
            long retryMaxBackoffMillis,
            List<String> fallbackModels,
            Boolean mockEnabled,
            Boolean requireApiKey) {

        public static final int DEFAULT_MAX_ATTEMPTS = 4;
        public static final long DEFAULT_RETRY_INITIAL_BACKOFF_MILLIS = 1_500L;
        public static final long DEFAULT_RETRY_MAX_BACKOFF_MILLIS = 15_000L;

        @ConstructorBinding
        public LlmProperties {
            if (baseUrl == null || baseUrl.isBlank()) {
                baseUrl = "http://127.0.0.1:4000/v1";
            }
            if (apiKey == null) {
                apiKey = "";
            }
            if (endpointPath != null && endpointPath.isBlank()) {
                endpointPath = null;
            }
            if (stripReasoningEffort == null) {
                stripReasoningEffort = Boolean.TRUE;
            }
            if (acquireTimeoutMillis < 1L) {
                acquireTimeoutMillis = 60_000L;
            }
            if (stream == null) {
                stream = Boolean.TRUE;
            }
            if (maxIters < 1) {
                maxIters = 12;
            }
            if (maxAttempts < 1) {
                maxAttempts = DEFAULT_MAX_ATTEMPTS;
            }
            if (retryInitialBackoffMillis < 1L) {
                retryInitialBackoffMillis = DEFAULT_RETRY_INITIAL_BACKOFF_MILLIS;
            }
            if (retryMaxBackoffMillis < 1L) {
                retryMaxBackoffMillis = DEFAULT_RETRY_MAX_BACKOFF_MILLIS;
            }
            if (retryMaxBackoffMillis < retryInitialBackoffMillis) {
                retryMaxBackoffMillis = retryInitialBackoffMillis;
            }
            fallbackModels = normalizeModelList(fallbackModels);
            if (mockEnabled == null) {
                mockEnabled = Boolean.FALSE;
            }
            if (requireApiKey == null) {
                requireApiKey = Boolean.FALSE;
            }
        }

        public LlmProperties(
                String baseUrl,
                String apiKey,
                String endpointPath,
                Boolean stripReasoningEffort,
                long acquireTimeoutMillis,
                Boolean stream,
                int maxIters,
                int maxAttempts,
                long retryInitialBackoffMillis,
                long retryMaxBackoffMillis,
                List<String> fallbackModels) {
            this(
                    baseUrl,
                    apiKey,
                    endpointPath,
                    stripReasoningEffort,
                    acquireTimeoutMillis,
                    stream,
                    maxIters,
                    maxAttempts,
                    retryInitialBackoffMillis,
                    retryMaxBackoffMillis,
                    fallbackModels,
                    Boolean.FALSE,
                    Boolean.FALSE);
        }

        public LlmProperties(
                String baseUrl,
                String apiKey,
                String endpointPath,
                Boolean stripReasoningEffort,
                long acquireTimeoutMillis,
                Boolean stream,
                int maxIters) {
            this(
                    baseUrl,
                    apiKey,
                    endpointPath,
                    stripReasoningEffort,
                    acquireTimeoutMillis,
                    stream,
                    maxIters,
                    DEFAULT_MAX_ATTEMPTS,
                    DEFAULT_RETRY_INITIAL_BACKOFF_MILLIS,
                    DEFAULT_RETRY_MAX_BACKOFF_MILLIS,
                    List.of(),
                    Boolean.FALSE,
                    Boolean.FALSE);
        }

        public boolean isStripReasoningEffort() {
            return Boolean.TRUE.equals(stripReasoningEffort);
        }

        public boolean isStream() {
            return Boolean.TRUE.equals(stream);
        }

        public boolean isMockEnabled() {
            return Boolean.TRUE.equals(mockEnabled);
        }

        public boolean isRequireApiKey() {
            return Boolean.TRUE.equals(requireApiKey);
        }

        public static LlmProperties defaults() {
            return new LlmProperties(
                    "http://127.0.0.1:4000/v1",
                    "",
                    null,
                    true,
                    60_000L,
                    true,
                    12,
                    DEFAULT_MAX_ATTEMPTS,
                    DEFAULT_RETRY_INITIAL_BACKOFF_MILLIS,
                    DEFAULT_RETRY_MAX_BACKOFF_MILLIS,
                    List.of(),
                    false,
                    false);
        }

        private static List<String> normalizeModelList(List<String> raw) {
            if (raw == null || raw.isEmpty()) {
                return List.of();
            }
            LinkedHashSet<String> cleaned = new LinkedHashSet<>();
            for (String item : raw) {
                if (item == null || item.isBlank()) {
                    continue;
                }
                for (String token : item.split(",")) {
                    String trimmed = token.trim();
                    if (!trimmed.isEmpty()) {
                        cleaned.add(trimmed);
                    }
                }
            }
            return cleaned.isEmpty() ? List.of() : List.copyOf(cleaned);
        }
    }

    /**
     * Optional AgentScope Studio tracing and message forwarding configuration.
     */
    public record StudioProperties(
            boolean enabled,
            String studioUrl,
            String tracingUrl,
            String project,
            String runName,
            int maxRetries,
            int reconnectAttempts) {

        public StudioProperties {
            if (studioUrl == null || studioUrl.isBlank()) {
                studioUrl = "http://127.0.0.1:3000";
            }
            if (tracingUrl != null && tracingUrl.isBlank()) {
                tracingUrl = null;
            }
            if (project == null || project.isBlank()) {
                project = "waker-java";
            }
            if (runName == null || runName.isBlank()) {
                runName = "waker-runtime";
            }
            if (maxRetries < 0) {
                maxRetries = 2;
            }
            if (reconnectAttempts < 0) {
                reconnectAttempts = 1;
            }
        }

        public static StudioProperties defaults() {
            return new StudioProperties(false, "http://127.0.0.1:3000", null, "waker-java", "waker-runtime", 2, 1);
        }
    }

    /**
     * AgentScope {@code AgentStateStore} persistence backend configuration ({@code memory} | {@code redis} | {@code file}).
     */
    public record StateStoreProperties(String type, String keyPrefix, long ttlSeconds, String fileRoot) {

        public StateStoreProperties {
            if (type == null || type.isBlank()) {
                type = "memory";
            } else {
                type = type.trim();
            }
            if (keyPrefix == null || keyPrefix.isBlank()) {
                keyPrefix = "waker:agent:state";
            } else {
                keyPrefix = keyPrefix.trim();
            }
            if (ttlSeconds < 0L) {
                ttlSeconds = 0L;
            }
            if (fileRoot == null || fileRoot.isBlank()) {
                fileRoot = ".waker/state";
            } else {
                fileRoot = fileRoot.trim();
            }
        }

        public static StateStoreProperties defaults() {
            return new StateStoreProperties("memory", "waker:agent:state", 604_800L, ".waker/state");
        }
    }

    /**
     * MCP client connection pool, lease management, and server registry configuration.
     */
    public record McpProperties(
            Boolean enabled,
            long leaseTtlSeconds,
            long idleEvictSeconds,
            long requestTimeoutSeconds,
            long initializationTimeoutSeconds,
            Map<String, McpServerProperties> servers) {

        @ConstructorBinding
        public McpProperties {
            if (enabled == null) {
                enabled = Boolean.TRUE;
            }
            if (leaseTtlSeconds < 1L) {
                leaseTtlSeconds = 300L;
            }
            if (idleEvictSeconds < 1L) {
                idleEvictSeconds = 600L;
            }
            if (requestTimeoutSeconds < 1L) {
                requestTimeoutSeconds = 30L;
            }
            if (initializationTimeoutSeconds < 1L) {
                initializationTimeoutSeconds = 15L;
            }
            servers = servers == null ? Map.of() : Collections.unmodifiableMap(new LinkedHashMap<>(servers));
        }

        public boolean isEnabled() {
            return Boolean.TRUE.equals(enabled);
        }

        public static McpProperties defaults() {
            return new McpProperties(true, 300L, 600L, 30L, 15L, Map.of());
        }
    }

    public record McpServerProperties(
            String scope,
            String transport,
            String url,
            String command,
            List<String> args,
            Map<String, String> env,
            Set<String> allowedEnvVars,
            Map<String, String> headers,
            Map<String, String> queryParams,
            List<String> allowTools,
            List<String> denyTools,
            Boolean defaultToolsEnabled,
            Boolean prefixToolNames,
            long timeoutSeconds,
            long initializationTimeoutSeconds,
            long idleTtlSeconds,
            Boolean enabled,
            String ownerUserId,
            McpOAuthProperties oauth) {

        @ConstructorBinding
        public McpServerProperties {
            args = args == null ? List.of() : List.copyOf(args);
            env = env == null ? Map.of() : Collections.unmodifiableMap(new LinkedHashMap<>(env));
            allowedEnvVars = allowedEnvVars == null
                    ? Set.of()
                    : Collections.unmodifiableSet(new LinkedHashSet<>(allowedEnvVars));
            headers = headers == null ? Map.of() : Collections.unmodifiableMap(new LinkedHashMap<>(headers));
            queryParams =
                    queryParams == null ? Map.of() : Collections.unmodifiableMap(new LinkedHashMap<>(queryParams));
            allowTools = allowTools == null ? List.of() : List.copyOf(allowTools);
            denyTools = denyTools == null ? List.of() : List.copyOf(denyTools);
            if (defaultToolsEnabled == null) {
                defaultToolsEnabled = Boolean.TRUE;
            }
            if (prefixToolNames == null) {
                prefixToolNames = Boolean.FALSE;
            }
            if (enabled == null) {
                enabled = Boolean.TRUE;
            }
            if (oauth == null) {
                oauth = McpOAuthProperties.defaults();
            }
        }

        public McpServerConfig toMcpServerConfig(String serverName, McpProperties parent) {
            long effectiveTimeout = timeoutSeconds > 0 ? timeoutSeconds : parent.requestTimeoutSeconds();
            long effectiveInitTimeout = initializationTimeoutSeconds > 0
                    ? initializationTimeoutSeconds
                    : parent.initializationTimeoutSeconds();
            Duration idleTtl = idleTtlSeconds > 0 ? Duration.ofSeconds(idleTtlSeconds) : null;
            McpServerConfig.Scope parsedScope = (scope != null && "personal".equalsIgnoreCase(scope.trim()))
                    ? McpServerConfig.Scope.PERSONAL
                    : McpServerConfig.Scope.GLOBAL;

            return McpServerConfig.builder()
                    .name(serverName)
                    .scope(parsedScope)
                    .transport(transport)
                    .url(url)
                    .command(command)
                    .args(args)
                    .env(env)
                    .allowedEnvVars(allowedEnvVars)
                    .headers(headers)
                    .queryParams(queryParams)
                    .allowTools(allowTools)
                    .denyTools(denyTools)
                    .defaultToolsEnabled(Boolean.TRUE.equals(defaultToolsEnabled))
                    .prefixToolNames(Boolean.TRUE.equals(prefixToolNames))
                    .timeout(Duration.ofSeconds(effectiveTimeout))
                    .initializationTimeout(Duration.ofSeconds(effectiveInitTimeout))
                    .idleTtl(idleTtl)
                    .enabled(Boolean.TRUE.equals(enabled))
                    .ownerUserId(ownerUserId)
                    .oauth(oauth.toOAuthConfig())
                    .build();
        }
    }

    public record McpOAuthProperties(
            boolean enabled,
            String tokenEndpoint,
            String clientId,
            String clientSecret,
            String scope,
            long refreshSkewSeconds) {

        @ConstructorBinding
        public McpOAuthProperties {
            if (refreshSkewSeconds < 0L) {
                refreshSkewSeconds = 30L;
            }
        }

        public static McpOAuthProperties defaults() {
            return new McpOAuthProperties(false, null, null, null, null, 30L);
        }

        public McpServerConfig.OAuthConfig toOAuthConfig() {
            long skew = refreshSkewSeconds > 0 ? refreshSkewSeconds : 30L;
            return new McpServerConfig.OAuthConfig(
                    enabled, tokenEndpoint, clientId, clientSecret, scope, Duration.ofSeconds(skew));
        }
    }

    /**
     * Progressive skills catalog and archive installation safety configuration.
     */
    public record SkillsProperties(
            Boolean enabled,
            String builtinRoot,
            String sharedRoot,
            String employeesRoot,
            int maxArchiveEntries,
            long maxEntryBytes,
            long maxTotalUncompressedBytes) {

        @ConstructorBinding
        public SkillsProperties {
            if (enabled == null) {
                enabled = Boolean.TRUE;
            }
            builtinRoot = (builtinRoot == null || builtinRoot.isBlank()) ? null : builtinRoot.trim();
            if (sharedRoot == null || sharedRoot.isBlank()) {
                sharedRoot = ".waker/skills/shared";
            } else {
                sharedRoot = sharedRoot.trim();
            }
            if (employeesRoot == null || employeesRoot.isBlank()) {
                employeesRoot = ".waker/skills/employees";
            } else {
                employeesRoot = employeesRoot.trim();
            }
            if (maxArchiveEntries < 1) {
                maxArchiveEntries = SkillInstaller.DEFAULT_MAX_ENTRIES;
            }
            if (maxEntryBytes < 1L) {
                maxEntryBytes = SkillInstaller.DEFAULT_MAX_ENTRY_BYTES;
            }
            if (maxTotalUncompressedBytes < maxEntryBytes) {
                maxTotalUncompressedBytes =
                        Math.max(maxEntryBytes, SkillInstaller.DEFAULT_MAX_TOTAL_UNCOMPRESSED_BYTES);
            }
        }

        public boolean isEnabled() {
            return Boolean.TRUE.equals(enabled);
        }

        public SkillInstaller.ArchiveLimits toArchiveLimits() {
            return new SkillInstaller.ArchiveLimits(maxArchiveEntries, maxEntryBytes, maxTotalUncompressedBytes);
        }

        public static SkillsProperties defaults() {
            return new SkillsProperties(
                    true,
                    null,
                    ".waker/skills/shared",
                    ".waker/skills/employees",
                    SkillInstaller.DEFAULT_MAX_ENTRIES,
                    SkillInstaller.DEFAULT_MAX_ENTRY_BYTES,
                    SkillInstaller.DEFAULT_MAX_TOTAL_UNCOMPRESSED_BYTES);
        }
    }

    /**
     * Workspace sandbox execution and built-in tools configuration ({@code local} | {@code docker}).
     */
    public record SandboxConfigProperties(
            Boolean enabled,
            String mode,
            String image,
            String platform,
            long memoryLimitBytes,
            long cpuQuota,
            long pidsLimit,
            String networkMode,
            int defaultTimeoutSeconds,
            int maxTimeoutSeconds,
            int maxOutputBytes,
            int maxFileBytes,
            long idleTtlSeconds,
            String workspaceRoot,
            String notesHostDir,
            String notesContainerPath,
            Boolean notesReadOnly,
            String dockerHost) {

        @ConstructorBinding
        public SandboxConfigProperties {
            if (enabled == null) {
                enabled = Boolean.TRUE;
            }
            mode = (mode == null || mode.isBlank()) ? "local" : mode.trim();
            image = (image == null || image.isBlank()) ? SandboxProperties.DEFAULT_IMAGE : image.trim();
            platform = (platform == null || platform.isBlank()) ? SandboxProperties.DEFAULT_PLATFORM : platform.trim();
            if (memoryLimitBytes <= 0L) {
                memoryLimitBytes = SandboxProperties.DEFAULT_MEMORY_LIMIT_BYTES;
            }
            if (cpuQuota <= 0L) {
                cpuQuota = SandboxProperties.DEFAULT_CPU_QUOTA;
            }
            if (pidsLimit <= 0L) {
                pidsLimit = SandboxProperties.DEFAULT_PIDS_LIMIT;
            }
            networkMode = (networkMode == null || networkMode.isBlank())
                    ? SandboxProperties.DEFAULT_NETWORK_MODE
                    : networkMode.trim();
            if (defaultTimeoutSeconds <= 0) {
                defaultTimeoutSeconds = SandboxProperties.DEFAULT_TIMEOUT_SECONDS;
            }
            if (maxTimeoutSeconds <= 0) {
                maxTimeoutSeconds = SandboxProperties.MAX_TIMEOUT_SECONDS;
            }
            if (maxOutputBytes <= 0) {
                maxOutputBytes = SandboxProperties.DEFAULT_MAX_OUTPUT_BYTES;
            }
            if (maxFileBytes <= 0) {
                maxFileBytes = SandboxProperties.DEFAULT_MAX_FILE_BYTES;
            }
            if (idleTtlSeconds <= 0L) {
                idleTtlSeconds = SandboxProperties.DEFAULT_IDLE_TTL_SECONDS;
            }
            workspaceRoot = (workspaceRoot == null || workspaceRoot.isBlank()) ? null : workspaceRoot.trim();
            notesHostDir = (notesHostDir == null || notesHostDir.isBlank()) ? null : notesHostDir.trim();
            notesContainerPath = (notesContainerPath == null || notesContainerPath.isBlank())
                    ? SandboxProperties.DEFAULT_NOTES_CONTAINER_PATH
                    : notesContainerPath.trim();
            if (notesReadOnly == null) {
                notesReadOnly = Boolean.TRUE;
            }
            dockerHost = (dockerHost == null || dockerHost.isBlank())
                    ? SandboxProperties.DEFAULT_DOCKER_HOST
                    : dockerHost.trim();
        }

        public boolean isEnabled() {
            return Boolean.TRUE.equals(enabled);
        }

        public SandboxProperties toSandboxProperties(String runtimeWorkspaceRoot) {
            String effectiveRoot = workspaceRoot != null
                    ? workspaceRoot
                    : Path.of(runtimeWorkspaceRoot)
                            .toAbsolutePath()
                            .normalize()
                            .resolve("employees")
                            .toString();
            return SandboxProperties.builder()
                    .mode(mode)
                    .image(image)
                    .platform(platform)
                    .memoryLimitBytes(memoryLimitBytes)
                    .cpuQuota(cpuQuota)
                    .pidsLimit(pidsLimit)
                    .networkMode(networkMode)
                    .defaultTimeoutSeconds(defaultTimeoutSeconds)
                    .maxTimeoutSeconds(maxTimeoutSeconds)
                    .maxOutputBytes(maxOutputBytes)
                    .maxFileBytes(maxFileBytes)
                    .idleTtlSeconds(idleTtlSeconds)
                    .workspaceRoot(effectiveRoot)
                    .notesHostDir(notesHostDir)
                    .notesContainerPath(notesContainerPath)
                    .notesReadOnly(Boolean.TRUE.equals(notesReadOnly))
                    .dockerHost(dockerHost)
                    .build();
        }

        public static SandboxConfigProperties defaults() {
            return new SandboxConfigProperties(
                    true,
                    "local",
                    SandboxProperties.DEFAULT_IMAGE,
                    SandboxProperties.DEFAULT_PLATFORM,
                    SandboxProperties.DEFAULT_MEMORY_LIMIT_BYTES,
                    SandboxProperties.DEFAULT_CPU_QUOTA,
                    SandboxProperties.DEFAULT_PIDS_LIMIT,
                    SandboxProperties.DEFAULT_NETWORK_MODE,
                    SandboxProperties.DEFAULT_TIMEOUT_SECONDS,
                    SandboxProperties.MAX_TIMEOUT_SECONDS,
                    SandboxProperties.DEFAULT_MAX_OUTPUT_BYTES,
                    SandboxProperties.DEFAULT_MAX_FILE_BYTES,
                    SandboxProperties.DEFAULT_IDLE_TTL_SECONDS,
                    null,
                    null,
                    SandboxProperties.DEFAULT_NOTES_CONTAINER_PATH,
                    true,
                    SandboxProperties.DEFAULT_DOCKER_HOST);
        }
    }
}
