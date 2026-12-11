package com.waker.runtime.mcp;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotSame;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.waker.common.trace.TraceContext;
import io.agentscope.core.message.TextBlock;
import io.agentscope.core.message.ToolResultBlock;
import io.agentscope.core.message.ToolUseBlock;
import io.agentscope.core.tool.ToolCallParam;
import io.agentscope.core.tool.Toolkit;
import io.agentscope.core.tool.mcp.McpClientWrapper;
import io.modelcontextprotocol.spec.McpSchema;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.Test;
import reactor.core.publisher.Mono;

class McpClientManagerTest {

    @Test
    void poolsConnectionsRebuildsOnOAuthRefreshAndEvictsIdleWhenUnleased() {
        McpOAuthTokenStoreTest.MutableClock clock =
                new McpOAuthTokenStoreTest.MutableClock(Instant.parse("2026-01-01T00:00:00Z"));
        McpOAuthTokenStore tokenStore = new McpOAuthTokenStore(clock);
        McpTaskLeaseManager leaseManager = new McpTaskLeaseManager(clock, Duration.ofSeconds(120));

        AtomicInteger tokenSeq = new AtomicInteger();
        McpOAuthTokenStore.TokenRefreshProvider refresher = (owner, cfg, prev) -> {
            int seq = tokenSeq.incrementAndGet();
            return new McpOAuthTokenStore.OAuthToken(
                    "tok-" + seq, "rt-" + seq, "Bearer", clock.instant().plusSeconds(100));
        };

        List<StubMcpClientWrapper> createdClients = new CopyOnWriteArrayList<>();
        CopyOnWriteArrayList<Map<String, String>> capturedHeaders = new CopyOnWriteArrayList<>();
        McpClientManager.McpClientFactory factory = (cfg, headers, env) -> {
            capturedHeaders.add(headers);
            StubMcpClientWrapper client =
                    new StubMcpClientWrapper(cfg.name(), List.of(mcpTool("search_code", "Search repository code")));
            createdClients.add(client);
            return client;
        };

        try (McpClientManager manager = new McpClientManager(
                tokenStore,
                leaseManager,
                factory,
                refresher,
                Map.of("CUSTOM_H", "h-val")::get,
                clock,
                Duration.ofSeconds(120),
                Duration.ofSeconds(60))) {

            manager.registerServer(McpServerConfig.builder()
                    .name("github")
                    .transport(McpServerConfig.Transport.STREAMABLE_HTTP)
                    .url("https://mcp.example.com/github")
                    .allowedEnvVars(Set.of("CUSTOM_H"))
                    .headers(Map.of("X-Custom", "${CUSTOM_H}"))
                    .oauth(new McpServerConfig.OAuthConfig(
                            true, "https://auth.example.com/token", "cid", "csec", "repo", Duration.ofSeconds(20)))
                    .build());

            try (TraceContext.Scope ignored = TraceContext.newTrace("user-1")
                    .withTraceId("trace-abc")
                    .withThreadId("thread-xyz")
                    .openScope()) {
                McpClientManager.PooledClientHandle handle1 = manager.acquireClient("github", "emp-a", "task-1");
                McpClientManager.PooledClientHandle handle2 = manager.acquireClient("github", "emp-a", "task-2");

                // Same poolKey reuses initialized client instance while holding 2 leases
                assertSame(handle1.client(), handle2.client());
                assertEquals(1, createdClients.size());
                assertEquals(1, manager.pooledConnectionCount());
                assertEquals(2, leaseManager.activeLeaseCount(McpClientManager.poolKey("github", "emp-a")));
                assertEquals("Bearer tok-1", capturedHeaders.get(0).get("Authorization"));
                assertEquals("h-val", capturedHeaders.get(0).get("X-Custom"));
                assertEquals("trace-abc", capturedHeaders.get(0).get("X-Trace-Id"));
                assertEquals("thread-xyz", capturedHeaders.get(0).get("X-Thread-Id"));

                handle1.close();
                assertEquals(1, leaseManager.activeLeaseCount(McpClientManager.poolKey("github", "emp-a")));

                // Active lease prevents idle eviction even after idleTtl elapses
                clock.advance(Duration.ofSeconds(70));
                assertEquals(0, manager.evictIdleConnections());
                assertFalse(createdClients.get(0).closed.get());

                // Advancing past OAuth skew (t+85s >= 100-20) triggers token refresh & transparent client rebuild
                clock.advance(Duration.ofSeconds(15));
                try (McpClientManager.PooledClientHandle rebuilt = manager.acquireClient("github", "emp-a", "task-3")) {
                    assertNotSame(handle2.client(), rebuilt.client());
                    assertEquals(2, createdClients.size());
                    assertTrue(createdClients.get(0).closed.get(), "Stale client must be closed on rebuild");
                    assertEquals("Bearer tok-2", capturedHeaders.get(1).get("Authorization"));
                }
                handle2.close();
            }

            // Now all leases are released; advance past idleTtl=60s -> evicted cleanly
            clock.advance(Duration.ofSeconds(65));
            assertEquals(1, manager.evictIdleConnections());
            assertEquals(0, manager.pooledConnectionCount());
            assertTrue(createdClients.get(1).closed.get());
        }
    }

    @Test
    void checksHealthWithReconnectAndRegistersFilteredToolsToToolkit() {
        McpOAuthTokenStoreTest.MutableClock clock =
                new McpOAuthTokenStoreTest.MutableClock(Instant.parse("2026-01-01T00:00:00Z"));
        McpOAuthTokenStore tokenStore = new McpOAuthTokenStore(clock);
        McpTaskLeaseManager leaseManager = new McpTaskLeaseManager(clock, Duration.ofSeconds(120));

        List<StubMcpClientWrapper> clients = new ArrayList<>();
        McpClientManager.McpClientFactory factory = (cfg, headers, env) -> {
            boolean shouldFailFirstProbe = clients.isEmpty();
            StubMcpClientWrapper wrapper = new StubMcpClientWrapper(
                    cfg.name(),
                    List.of(
                            mcpTool("search_code", "Search code"),
                            mcpTool("read_issue", "Read issue"),
                            mcpTool("delete_repo", "Delete repo"),
                            mcpTool("admin_reset", "Admin reset")),
                    shouldFailFirstProbe);
            clients.add(wrapper);
            return wrapper;
        };

        try (McpClientManager manager = new McpClientManager(
                tokenStore,
                leaseManager,
                factory,
                null,
                key -> null,
                clock,
                Duration.ofSeconds(120),
                Duration.ofSeconds(300))) {

            manager.registerServer(McpServerConfig.builder()
                    .name("github")
                    .transport(McpServerConfig.Transport.SSE)
                    .url("https://mcp.example.com/sse")
                    .allowTools(List.of("search_code", "read_issue", "delete_repo"))
                    .denyTools(List.of("delete_repo"))
                    .prefixToolNames(true)
                    .build());

            // Seed unhealthy client in pool via acquireClient -> then checkHealth detects failure and reconnects
            try (McpClientManager.PooledClientHandle initial = manager.acquireClient("github", "emp-1", "t-probe")) {
                assertSame(clients.get(0), initial.client());
            }

            McpClientManager.McpHealthReport report = manager.checkHealth("github", "emp-1");
            assertEquals(McpClientManager.HealthStatus.HEALTHY, report.status());
            assertEquals(1, report.reconnectAttempts());
            assertEquals(4, report.toolCount());
            assertEquals(2, clients.size());
            assertTrue(clients.get(0).closed.get());

            // Mount filtered tools onto AgentScope Toolkit (server filter + employee whitelist)
            Toolkit toolkit = new Toolkit();
            try (McpClientManager.RegisteredMcpBinding binding = manager.registerTools(
                    toolkit,
                    "github",
                    "emp-1",
                    "session-42",
                    List.of("mcp:github:search_code", "mcp:github:delete_repo"))) {
                assertEquals(List.of("github_search_code"), binding.registeredToolNames());
                assertEquals(Set.of("github_search_code"), toolkit.getToolNames());

                ToolResultBlock result = toolkit.callTool(ToolCallParam.builder()
                                .toolUseBlock(ToolUseBlock.builder()
                                        .id("call-1")
                                        .name("github_search_code")
                                        .input(Map.of("q", "waker"))
                                        .build())
                                .input(Map.of("q", "waker"))
                                .build())
                        .block();
                assertEquals(1, result.getOutput().size());
                assertTrue(((TextBlock) result.getOutput().get(0)).getText().contains("search_code:waker"));
            }
            assertEquals(0, leaseManager.activeLeaseCount(McpClientManager.poolKey("github", "emp-1")));
        }
    }

    private static McpSchema.Tool mcpTool(String name, String description) {
        return McpSchema.Tool.builder()
                .name(name)
                .description(description)
                .inputSchema(new McpSchema.JsonSchema(
                        "object", Map.of("q", Map.of("type", "string")), List.of(), true, null, null))
                .build();
    }

    static final class StubMcpClientWrapper extends McpClientWrapper {

        private final List<McpSchema.Tool> tools;
        private final boolean failOnListTools;
        final AtomicBoolean closed = new AtomicBoolean(false);
        final AtomicInteger callCount = new AtomicInteger();

        StubMcpClientWrapper(String name, List<McpSchema.Tool> tools) {
            this(name, tools, false);
        }

        StubMcpClientWrapper(String name, List<McpSchema.Tool> tools, boolean failOnListTools) {
            super(name);
            this.tools = List.copyOf(tools);
            this.failOnListTools = failOnListTools;
        }

        @Override
        public Mono<Void> initialize() {
            return Mono.fromRunnable(() -> this.initialized = true);
        }

        @Override
        public Mono<List<McpSchema.Tool>> listTools() {
            if (failOnListTools) {
                return Mono.error(new IllegalStateException("Simulated MCP transport disconnect"));
            }
            return Mono.just(tools);
        }

        @Override
        public Mono<McpSchema.CallToolResult> callTool(String name, Map<String, Object> arguments) {
            return callTool(name, arguments, Map.of());
        }

        @Override
        public Mono<McpSchema.CallToolResult> callTool(
                String name, Map<String, Object> arguments, Map<String, Object> meta) {
            callCount.incrementAndGet();
            Object query = arguments == null ? "" : arguments.getOrDefault("q", "");
            return Mono.just(new McpSchema.CallToolResult(name + ":" + query, false));
        }

        @Override
        public void close() {
            closed.set(true);
            this.initialized = false;
        }
    }
}
