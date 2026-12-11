package com.waker.runtime.mcp;

import com.waker.common.error.ErrorCode;
import com.waker.common.error.WakerException;
import com.waker.common.trace.TraceContext;
import io.agentscope.core.tool.Toolkit;
import io.agentscope.core.tool.mcp.McpClientBuilder;
import io.agentscope.core.tool.mcp.McpClientWrapper;
import io.modelcontextprotocol.spec.McpSchema;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Collection;
import java.util.Collections;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.locks.ReentrantLock;
import java.util.function.Function;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.DisposableBean;

/**
 * Manages MCP server configurations, OAuth-authenticated pooled {@link McpClientWrapper}
 * instances, lease-backed connection borrowing, health checks with reconnect recovery, idle
 * eviction, and filtered registration into AgentScope {@link Toolkit}.
 *
 * <p>Uses per-pool-key {@link ReentrantLock} instances exclusively (no {@code synchronized}) to
 * remain virtual-thread friendly.
 */
public final class McpClientManager implements AutoCloseable, DisposableBean {

    private static final Logger log = LoggerFactory.getLogger(McpClientManager.class);
    public static final Duration DEFAULT_IDLE_TTL = Duration.ofMinutes(10);

    public enum HealthStatus {
        HEALTHY,
        DISCONNECTED,
        DISABLED
    }

    public record McpHealthReport(
            String serverName,
            String ownerKey,
            HealthStatus status,
            int reconnectAttempts,
            int toolCount,
            Instant checkedAt,
            String detail) {}

    /**
     * Pluggable factory creating {@link McpClientWrapper} instances from resolved configuration.
     */
    @FunctionalInterface
    public interface McpClientFactory {
        McpClientWrapper create(
                McpServerConfig config, Map<String, String> resolvedHeaders, Map<String, String> resolvedEnv);
    }

    public record RegisteredMcpBinding(String serverName, List<String> registeredToolNames, PooledClientHandle handle)
            implements AutoCloseable {

        public RegisteredMcpBinding {
            registeredToolNames = registeredToolNames == null ? List.of() : List.copyOf(registeredToolNames);
        }

        @Override
        public void close() {
            if (handle != null) {
                handle.close();
            }
        }
    }

    /**
     * Lease-backed handle to a pooled {@link McpClientWrapper}. Closing the handle releases the
     * task/session lease without shutting down the shared pooled client.
     */
    public static final class PooledClientHandle implements AutoCloseable {

        private final String poolKey;
        private final McpServerConfig config;
        private final McpClientWrapper client;
        private final McpTaskLeaseManager.McpLease lease;

        private PooledClientHandle(
                String poolKey, McpServerConfig config, McpClientWrapper client, McpTaskLeaseManager.McpLease lease) {
            this.poolKey = poolKey;
            this.config = config;
            this.client = client;
            this.lease = lease;
        }

        public String poolKey() {
            return poolKey;
        }

        public McpServerConfig config() {
            return config;
        }

        public McpClientWrapper client() {
            return client;
        }

        public McpTaskLeaseManager.McpLease lease() {
            return lease;
        }

        @Override
        public void close() {
            lease.close();
        }
    }

    private final McpOAuthTokenStore tokenStore;
    private final McpTaskLeaseManager leaseManager;
    private final McpClientFactory clientFactory;
    private final McpOAuthTokenStore.TokenRefreshProvider oauthRefreshProvider;
    private final Function<String, String> envLookup;
    private final Clock clock;
    private final Duration defaultLeaseTtl;
    private final Duration defaultIdleTtl;

    private final ConcurrentHashMap<String, McpServerConfig> servers = new ConcurrentHashMap<>();
    private final ConcurrentHashMap<String, PooledClientEntry> pool = new ConcurrentHashMap<>();
    private final ConcurrentHashMap<String, ReentrantLock> poolLocks = new ConcurrentHashMap<>();

    public McpClientManager(McpOAuthTokenStore tokenStore, McpTaskLeaseManager leaseManager) {
        this(
                tokenStore,
                leaseManager,
                new AgentScopeMcpClientFactory(System::getenv),
                McpOAuthTokenStore.HttpOAuthTokenRefresher.createDefault(),
                System::getenv,
                Clock.systemUTC(),
                McpTaskLeaseManager.DEFAULT_LEASE_TTL,
                DEFAULT_IDLE_TTL);
    }

    public McpClientManager(
            McpOAuthTokenStore tokenStore,
            McpTaskLeaseManager leaseManager,
            McpClientFactory clientFactory,
            McpOAuthTokenStore.TokenRefreshProvider oauthRefreshProvider,
            Function<String, String> envLookup,
            Clock clock,
            Duration defaultLeaseTtl,
            Duration defaultIdleTtl) {
        this.tokenStore = Objects.requireNonNull(tokenStore, "tokenStore must not be null");
        this.leaseManager = Objects.requireNonNull(leaseManager, "leaseManager must not be null");
        this.clientFactory = Objects.requireNonNull(clientFactory, "clientFactory must not be null");
        this.oauthRefreshProvider = oauthRefreshProvider;
        this.envLookup = Objects.requireNonNull(envLookup, "envLookup must not be null");
        this.clock = Objects.requireNonNull(clock, "clock must not be null");
        if (defaultLeaseTtl == null || defaultLeaseTtl.isNegative() || defaultLeaseTtl.isZero()) {
            throw new WakerException(ErrorCode.INVALID_ARGUMENT, "defaultLeaseTtl must be positive");
        }
        if (defaultIdleTtl == null || defaultIdleTtl.isNegative() || defaultIdleTtl.isZero()) {
            throw new WakerException(ErrorCode.INVALID_ARGUMENT, "defaultIdleTtl must be positive");
        }
        this.defaultLeaseTtl = defaultLeaseTtl;
        this.defaultIdleTtl = defaultIdleTtl;
    }

    public void registerServer(McpServerConfig config) {
        Objects.requireNonNull(config, "config must not be null");
        config.validate();
        servers.put(config.name(), config);
    }

    public void registerServers(Collection<McpServerConfig> configs) {
        if (configs == null) {
            return;
        }
        for (McpServerConfig config : configs) {
            if (config != null) {
                registerServer(config);
            }
        }
    }

    public void unregisterServer(String serverName) {
        if (serverName == null || serverName.isBlank()) {
            return;
        }
        String target = serverName.trim();
        servers.remove(target);
        for (String poolKey : Set.copyOf(pool.keySet())) {
            if (poolKey.startsWith(target + "::")) {
                evictPoolKeyUnconditionally(poolKey);
            }
        }
    }

    public Optional<McpServerConfig> getServer(String serverName) {
        if (serverName == null || serverName.isBlank()) {
            return Optional.empty();
        }
        return Optional.ofNullable(servers.get(serverName.trim()));
    }

    public List<McpServerConfig> listServers() {
        return servers.values().stream()
                .sorted((a, b) -> a.name().compareToIgnoreCase(b.name()))
                .toList();
    }

    public PooledClientHandle acquireClient(String serverName, String ownerKey, String taskOrSessionId) {
        return acquireClient(serverName, ownerKey, taskOrSessionId, defaultLeaseTtl);
    }

    /**
     * Borrow a pooled and initialized {@link McpClientWrapper} backed by a task/session lease.
     * Rebuilds the pooled client transparently if configuration or OAuth token fingerprint changed.
     */
    public PooledClientHandle acquireClient(
            String serverName, String ownerKey, String taskOrSessionId, Duration leaseTtl) {
        McpServerConfig config = requireEnabledServer(serverName);
        String effectiveOwner = normalizeOwner(ownerKey);
        String key = poolKey(config.name(), effectiveOwner);

        Map<String, String> headers = buildContextHeaders(config, effectiveOwner);
        Map<String, String> env = config.resolveEnvironment(envLookup);
        String fingerprint = computeFingerprint(config, headers, env);

        ReentrantLock lock = poolLocks.computeIfAbsent(key, ignored -> new ReentrantLock());
        lock.lock();
        try {
            PooledClientEntry existing = pool.get(key);
            if (existing == null || !existing.fingerprint.equals(fingerprint) || !existing.client.isInitialized()) {
                if (existing != null) {
                    closeClientQuietly(existing.client, key);
                    pool.remove(key, existing);
                }
                McpClientWrapper fresh = createAndInitializeClient(config, headers, env);
                existing = new PooledClientEntry(key, config, fresh, fingerprint, clock.instant());
                pool.put(key, existing);
            }
            McpTaskLeaseManager.McpLease lease =
                    leaseManager.acquireLease(key, taskOrSessionId, leaseTtl == null ? defaultLeaseTtl : leaseTtl);
            return new PooledClientHandle(key, config, existing.client, lease);
        } finally {
            lock.unlock();
        }
    }

    /**
     * Build forwarded HTTP/context headers including resolved configured headers, trace headers, and
     * active OAuth bearer token when OAuth is enabled.
     */
    public Map<String, String> buildContextHeaders(McpServerConfig config, String ownerKey) {
        Objects.requireNonNull(config, "config must not be null");
        Map<String, String> headers = new LinkedHashMap<>(config.resolveHeaders(envLookup));
        TraceContext trace = TraceContext.current();
        if (trace.traceId() != null && !trace.traceId().isBlank()) {
            headers.put("X-Trace-Id", trace.traceId());
        }
        if (trace.threadId() != null && !trace.threadId().isBlank()) {
            headers.put("X-Thread-Id", trace.threadId());
        }
        if (trace.runId() != null && !trace.runId().isBlank()) {
            headers.put("X-Run-Id", trace.runId());
        }
        String effectiveOwner = normalizeOwner(ownerKey);
        if (!"global".equals(effectiveOwner)) {
            headers.put("X-User-Id", effectiveOwner);
        }
        if (config.oauth().enabled()) {
            McpOAuthTokenStore.OAuthToken token = tokenStore.getOrRefresh(effectiveOwner, config, oauthRefreshProvider);
            headers.put("Authorization", token.toAuthorizationHeader());
        }
        return Collections.unmodifiableMap(headers);
    }

    /**
     * Discover tools from the specified MCP server, filter them against both server allow/deny rules
     * and optional employee whitelist, and register permitted tools into {@link Toolkit}.
     */
    public RegisteredMcpBinding registerTools(
            Toolkit toolkit,
            String serverName,
            String ownerKey,
            String taskOrSessionId,
            Collection<String> employeeToolWhitelist) {
        Objects.requireNonNull(toolkit, "toolkit must not be null");
        McpServerConfig config = requireEnabledServer(serverName);

        if (employeeToolWhitelist != null && !hasAnyServerAuthorization(config.name(), employeeToolWhitelist)) {
            return new RegisteredMcpBinding(config.name(), List.of(), null);
        }

        PooledClientHandle handle = acquireClient(config.name(), ownerKey, taskOrSessionId);
        try {
            List<McpSchema.Tool> remoteTools = listToolsWithTimeout(handle.client(), config);
            List<String> allowedToolNames = new ArrayList<>();
            for (McpSchema.Tool tool : remoteTools) {
                if (tool == null || tool.name() == null || tool.name().isBlank()) {
                    continue;
                }
                String toolName = tool.name().trim();
                if (!config.isToolAllowed(toolName)) {
                    continue;
                }
                if (!isToolAuthorizedForEmployee(config.name(), toolName, employeeToolWhitelist)) {
                    continue;
                }
                allowedToolNames.add(toolName);
            }

            if (allowedToolNames.isEmpty()) {
                handle.close();
                return new RegisteredMcpBinding(config.name(), List.of(), null);
            }

            Toolkit.ToolRegistration registration =
                    toolkit.registration().mcpClient(handle.client()).enableTools(allowedToolNames);
            if (config.prefixToolNames()) {
                registration.mcpToolNamePrefix(config.name() + "_");
            }
            registration.apply();

            List<String> registeredNames = config.prefixToolNames()
                    ? allowedToolNames.stream()
                            .map(n -> config.name() + "_" + n)
                            .toList()
                    : List.copyOf(allowedToolNames);

            log.info(
                    "Registered {} MCP tool(s) from server '{}' (owner={}): {}",
                    registeredNames.size(),
                    config.name(),
                    normalizeOwner(ownerKey),
                    registeredNames);
            return new RegisteredMcpBinding(config.name(), registeredNames, handle);
        } catch (RuntimeException ex) {
            handle.close();
            if (ex instanceof WakerException) {
                throw ex;
            }
            throw new WakerException(
                    ErrorCode.UPSTREAM_ERROR,
                    "Failed to register tools from MCP server " + config.name() + ": " + ex.getMessage(),
                    ex);
        }
    }

    /**
     * Check health of an MCP server connection and attempt one automatic reconnect if the pooled
     * client fails probing.
     */
    public McpHealthReport checkHealth(String serverName, String ownerKey) {
        McpServerConfig config = servers.get(serverName == null ? "" : serverName.trim());
        if (config == null) {
            throw new WakerException(ErrorCode.NOT_FOUND, "MCP server not found: " + serverName);
        }
        String effectiveOwner = normalizeOwner(ownerKey);
        if (!config.enabled()) {
            return new McpHealthReport(
                    config.name(), effectiveOwner, HealthStatus.DISABLED, 0, 0, clock.instant(), "Disabled");
        }

        String key = poolKey(config.name(), effectiveOwner);
        ReentrantLock lock = poolLocks.computeIfAbsent(key, ignored -> new ReentrantLock());
        lock.lock();
        try {
            Map<String, String> headers = buildContextHeaders(config, effectiveOwner);
            Map<String, String> env = config.resolveEnvironment(envLookup);
            String fingerprint = computeFingerprint(config, headers, env);

            int reconnectAttempts = 0;
            PooledClientEntry entry = pool.get(key);
            if (entry != null && entry.fingerprint.equals(fingerprint)) {
                try {
                    List<McpSchema.Tool> tools = listToolsWithTimeout(entry.client, config);
                    return new McpHealthReport(
                            config.name(),
                            effectiveOwner,
                            HealthStatus.HEALTHY,
                            0,
                            tools.size(),
                            clock.instant(),
                            "OK");
                } catch (Exception ex) {
                    log.warn("Pooled MCP client '{}' failed health probe, reconnecting: {}", key, ex.getMessage());
                    closeClientQuietly(entry.client, key);
                    pool.remove(key, entry);
                    reconnectAttempts = 1;
                }
            }

            try {
                McpClientWrapper fresh = createAndInitializeClient(config, headers, env);
                List<McpSchema.Tool> tools = listToolsWithTimeout(fresh, config);
                pool.put(key, new PooledClientEntry(key, config, fresh, fingerprint, clock.instant()));
                leaseManager.recordImmediateUse(key);
                return new McpHealthReport(
                        config.name(),
                        effectiveOwner,
                        HealthStatus.HEALTHY,
                        reconnectAttempts,
                        tools.size(),
                        clock.instant(),
                        reconnectAttempts > 0 ? "Reconnected" : "Connected");
            } catch (Exception ex) {
                return new McpHealthReport(
                        config.name(),
                        effectiveOwner,
                        HealthStatus.DISCONNECTED,
                        Math.max(1, reconnectAttempts),
                        0,
                        clock.instant(),
                        "Connection failed: " + ex.getMessage());
            }
        } finally {
            lock.unlock();
        }
    }

    /**
     * Purge expired leases and evict idle pooled connections whose idle duration exceeds their
     * configured TTL while respecting active leases.
     */
    public int evictIdleConnections() {
        leaseManager.purgeExpiredLeases();
        int evicted = 0;
        for (String key : Set.copyOf(pool.keySet())) {
            ReentrantLock lock = poolLocks.computeIfAbsent(key, ignored -> new ReentrantLock());
            lock.lock();
            try {
                PooledClientEntry entry = pool.get(key);
                if (entry == null) {
                    continue;
                }
                Duration effectiveIdleTtl = entry.config.idleTtl() != null ? entry.config.idleTtl() : defaultIdleTtl;
                if (leaseManager.isIdleEligible(key, effectiveIdleTtl)) {
                    pool.remove(key, entry);
                    closeClientQuietly(entry.client, key);
                    leaseManager.removePoolEntryIfUnused(key);
                    evicted++;
                }
            } finally {
                lock.unlock();
            }
        }
        return evicted;
    }

    public int pooledConnectionCount() {
        return pool.size();
    }

    public static String poolKey(String serverName, String ownerKey) {
        return serverName.trim() + "::" + normalizeOwner(ownerKey);
    }

    /**
     * Determine whether an employee whitelist allows at least one tool from {@code serverName}.
     */
    public static boolean hasAnyServerAuthorization(String serverName, Collection<String> employeeToolWhitelist) {
        if (employeeToolWhitelist == null) {
            return true;
        }
        if (employeeToolWhitelist.isEmpty()) {
            return false;
        }
        String serverPrefix = "mcp:" + serverName.toLowerCase(Locale.ROOT) + ":";
        String serverWildcard = "mcp:" + serverName.toLowerCase(Locale.ROOT);
        for (String rawPattern : employeeToolWhitelist) {
            if (rawPattern == null || rawPattern.isBlank()) {
                continue;
            }
            String pattern = rawPattern.trim().toLowerCase(Locale.ROOT);
            if ("mcp:*".equals(pattern)
                    || "*".equals(pattern)
                    || serverWildcard.equals(pattern)
                    || pattern.startsWith(serverPrefix)) {
                return true;
            }
            if (!pattern.startsWith("mcp:") && !isBuiltInCategory(pattern)) {
                return true;
            }
        }
        return false;
    }

    public static boolean isToolAuthorizedForEmployee(
            String serverName, String toolName, Collection<String> employeeToolWhitelist) {
        if (employeeToolWhitelist == null) {
            return true;
        }
        if (employeeToolWhitelist.isEmpty()) {
            return false;
        }
        String normalizedServer = serverName.toLowerCase(Locale.ROOT);
        String normalizedTool = toolName.toLowerCase(Locale.ROOT);
        for (String rawPattern : employeeToolWhitelist) {
            if (rawPattern == null || rawPattern.isBlank()) {
                continue;
            }
            String pattern = rawPattern.trim().toLowerCase(Locale.ROOT);
            if ("*".equals(pattern)
                    || "mcp:*".equals(pattern)
                    || ("mcp:" + normalizedServer).equals(pattern)
                    || ("mcp:" + normalizedServer + ":*").equals(pattern)
                    || ("mcp:" + normalizedServer + ":" + normalizedTool).equals(pattern)
                    || normalizedTool.equals(pattern)
                    || (normalizedServer + "_" + normalizedTool).equals(pattern)) {
                return true;
            }
        }
        return false;
    }

    private static boolean isBuiltInCategory(String pattern) {
        return "shell".equals(pattern)
                || "filesystem".equals(pattern)
                || "web".equals(pattern)
                || "memory".equals(pattern);
    }

    private McpServerConfig requireEnabledServer(String serverName) {
        if (serverName == null || serverName.isBlank()) {
            throw new WakerException(ErrorCode.INVALID_ARGUMENT, "MCP serverName must not be blank");
        }
        McpServerConfig config = servers.get(serverName.trim());
        if (config == null) {
            throw new WakerException(ErrorCode.NOT_FOUND, "MCP server not found: " + serverName);
        }
        if (!config.enabled()) {
            throw new WakerException(ErrorCode.FORBIDDEN, "MCP server is disabled: " + config.name());
        }
        return config;
    }

    private McpClientWrapper createAndInitializeClient(
            McpServerConfig config, Map<String, String> headers, Map<String, String> env) {
        McpClientWrapper client = null;
        try {
            client = clientFactory.create(config, headers, env);
            if (client == null) {
                throw new WakerException(
                        ErrorCode.UPSTREAM_ERROR, "McpClientFactory returned null for server " + config.name());
            }
            client.initialize().block(config.initializationTimeout());
            return client;
        } catch (WakerException ex) {
            closeClientQuietly(client, config.name());
            throw ex;
        } catch (Exception ex) {
            closeClientQuietly(client, config.name());
            throw new WakerException(
                    ErrorCode.UPSTREAM_ERROR,
                    "Failed to initialize MCP client for server " + config.name() + ": " + ex.getMessage(),
                    ex);
        }
    }

    private static List<McpSchema.Tool> listToolsWithTimeout(McpClientWrapper client, McpServerConfig config) {
        List<McpSchema.Tool> tools = client.listTools().block(config.timeout());
        return tools == null ? List.of() : tools;
    }

    private void evictPoolKeyUnconditionally(String key) {
        ReentrantLock lock = poolLocks.computeIfAbsent(key, ignored -> new ReentrantLock());
        lock.lock();
        try {
            PooledClientEntry removed = pool.remove(key);
            if (removed != null) {
                closeClientQuietly(removed.client, key);
            }
            leaseManager.removePoolEntryIfUnused(key);
        } finally {
            lock.unlock();
        }
    }

    private static String normalizeOwner(String ownerKey) {
        return (ownerKey == null || ownerKey.isBlank()) ? "global" : ownerKey.trim();
    }

    private static void closeClientQuietly(McpClientWrapper client, String poolKey) {
        if (client == null) {
            return;
        }
        try {
            client.close();
        } catch (Exception ex) {
            log.warn("Error closing pooled MCP client '{}': {}", poolKey, ex.getMessage());
        }
    }

    private static String computeFingerprint(
            McpServerConfig config, Map<String, String> headers, Map<String, String> env) {
        try {
            MessageDigest digest = MessageDigest.getInstance("SHA-256");
            StringBuilder sb = new StringBuilder();
            sb.append(config.name())
                    .append('|')
                    .append(config.transport())
                    .append('|')
                    .append(config.url())
                    .append('|')
                    .append(config.command())
                    .append('|')
                    .append(config.args())
                    .append('|')
                    .append(config.queryParams())
                    .append('|')
                    .append(config.timeout())
                    .append('|')
                    .append(config.initializationTimeout());
            headers.entrySet().stream()
                    .sorted(Map.Entry.comparingByKey())
                    .forEach(e -> sb.append('|').append(e.getKey()).append('=').append(e.getValue()));
            env.entrySet().stream()
                    .sorted(Map.Entry.comparingByKey())
                    .forEach(e -> sb.append('|').append(e.getKey()).append('=').append(e.getValue()));
            byte[] hash = digest.digest(sb.toString().getBytes(StandardCharsets.UTF_8));
            return HexFormat.of().formatHex(hash);
        } catch (NoSuchAlgorithmException ex) {
            throw new IllegalStateException("SHA-256 unavailable", ex);
        }
    }

    @Override
    public void destroy() {
        close();
    }

    @Override
    public void close() {
        for (String key : Set.copyOf(pool.keySet())) {
            evictPoolKeyUnconditionally(key);
        }
    }

    private record PooledClientEntry(
            String poolKey, McpServerConfig config, McpClientWrapper client, String fingerprint, Instant createdAt) {}

    /**
     * Default {@link McpClientFactory} backed by AgentScope's {@link McpClientBuilder}.
     */
    public static final class AgentScopeMcpClientFactory implements McpClientFactory {

        private final Function<String, String> envLookup;

        public AgentScopeMcpClientFactory(Function<String, String> envLookup) {
            this.envLookup = Objects.requireNonNull(envLookup, "envLookup must not be null");
        }

        @Override
        public McpClientWrapper create(
                McpServerConfig config, Map<String, String> resolvedHeaders, Map<String, String> resolvedEnv) {
            McpClientBuilder builder = McpClientBuilder.create(config.name())
                    .timeout(config.timeout())
                    .initializationTimeout(config.initializationTimeout());

            switch (config.transport()) {
                case STDIO -> builder.stdioTransport(config.command(), config.resolveArgs(envLookup), resolvedEnv);
                case SSE -> {
                    String resolvedUrl = config.resolveUrl(envLookup);
                    builder.sseTransport(resolvedUrl);
                    if (!resolvedHeaders.isEmpty()) {
                        builder.headers(resolvedHeaders);
                    }
                    Map<String, String> queryParams = config.resolveQueryParams(envLookup);
                    if (!queryParams.isEmpty()) {
                        builder.queryParams(queryParams);
                    }
                }
                case STREAMABLE_HTTP -> {
                    String resolvedUrl = config.resolveUrl(envLookup);
                    builder.streamableHttpTransport(resolvedUrl);
                    if (!resolvedHeaders.isEmpty()) {
                        builder.headers(resolvedHeaders);
                    }
                    Map<String, String> queryParams = config.resolveQueryParams(envLookup);
                    if (!queryParams.isEmpty()) {
                        builder.queryParams(queryParams);
                    }
                }
            }
            return builder.buildSync();
        }
    }
}
