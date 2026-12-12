package com.waker.runtime.agent;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNotSame;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.waker.common.error.WakerException;
import com.waker.common.limiter.PriorityLlmLimiter;
import com.waker.runtime.config.WakerRuntimeProperties;
import com.waker.runtime.employee.DigitalEmployeeProfile;
import com.waker.runtime.employee.InMemoryDigitalEmployeeRegistry;
import com.waker.runtime.llm.LlmMetricsRecorder;
import com.waker.runtime.llm.PriorityGuardedModel;
import com.waker.runtime.llm.WakerLlmModelFactory;
import com.waker.runtime.mcp.McpClientManager;
import com.waker.runtime.mcp.McpOAuthTokenStore;
import com.waker.runtime.mcp.McpServerConfig;
import com.waker.runtime.mcp.McpTaskLeaseManager;
import com.waker.runtime.skills.SkillCatalog;
import com.waker.runtime.studio.AgentScopeStudioLifecycle;
import io.agentscope.core.agent.RuntimeContext;
import io.agentscope.core.message.Msg;
import io.agentscope.core.message.MsgRole;
import io.agentscope.core.message.TextBlock;
import io.agentscope.core.message.ToolResultBlock;
import io.agentscope.core.message.ToolUseBlock;
import io.agentscope.core.model.ChatResponse;
import io.agentscope.core.model.GenerateOptions;
import io.agentscope.core.model.Model;
import io.agentscope.core.model.ToolSchema;
import io.agentscope.core.state.InMemoryAgentStateStore;
import io.agentscope.core.tool.ToolCallParam;
import io.agentscope.core.tool.mcp.McpClientWrapper;
import io.agentscope.harness.agent.HarnessAgent;
import io.modelcontextprotocol.spec.McpSchema;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Clock;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.CopyOnWriteArrayList;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;

class DigitalEmployeeAgentFactoryTest {

    @TempDir
    Path tempDir;

    @Test
    void buildsIsolatedHarnessAgentsAndPreservesPerSessionMemory() {
        InMemoryDigitalEmployeeRegistry registry = new InMemoryDigitalEmployeeRegistry();
        PriorityLlmLimiter limiter = new PriorityLlmLimiter(2);
        CopyOnWriteArrayList<List<Msg>> seenHistories = new CopyOnWriteArrayList<>();

        WakerLlmModelFactory modelFactory = modelName -> {
            String resolved = (modelName == null || modelName.isBlank()) ? "test-default-model" : modelName;
            Model stub = new Model() {
                @Override
                public Flux<ChatResponse> stream(List<Msg> messages, List<ToolSchema> tools, GenerateOptions options) {
                    seenHistories.add(List.copyOf(messages));
                    long userTurns = messages.stream()
                            .filter(m -> m.getRole() == MsgRole.USER)
                            .count();
                    String reply = "model=" + resolved + "|turns=" + userTurns + "|last="
                            + messages.get(messages.size() - 1).getTextContent();
                    return Flux.just(ChatResponse.builder()
                            .content(List.of(TextBlock.builder().text(reply).build()))
                            .finishReason("stop")
                            .build());
                }

                @Override
                public String getModelName() {
                    return resolved;
                }
            };
            return new PriorityGuardedModel(stub, limiter, 2000L, true, LlmMetricsRecorder.noop(limiter));
        };

        WakerRuntimeProperties properties = new WakerRuntimeProperties(
                tempDir.toString(),
                "test-default-model",
                2,
                WakerRuntimeProperties.LlmProperties.defaults(),
                WakerRuntimeProperties.StudioProperties.defaults());

        InMemoryAgentStateStore stateStore = new InMemoryAgentStateStore();
        AgentScopeStudioLifecycle studioLifecycle = new AgentScopeStudioLifecycle(properties.studio());

        try (DigitalEmployeeAgentFactory factory =
                new DigitalEmployeeAgentFactory(registry, modelFactory, properties, stateStore, studioLifecycle)) {
            HarnessAgent analyst = factory.getOrCreateAgent("research-analyst");
            assertNotNull(analyst.getAgentId());
            assertEquals("研究分析师", analyst.getName());
            assertEquals("行业与技术研究专家", analyst.getDescription());
            assertEquals("test-default-model", analyst.getModel().getModelName());
            assertTrue(Files.isDirectory(tempDir.resolve("employees").resolve("research-analyst")));
            assertTrue(
                    analyst.getToolkit().getToolNames().contains("execute"),
                    "Built-in research-analyst includes bash in default allowedTools");

            // Employee without bash/shell in allowedTools must keep shell disabled
            registry.save(DigitalEmployeeProfile.builder()
                    .employeeId("minimal-bot")
                    .name("Minimal Bot")
                    .role("Restricted Helper")
                    .enabled(true)
                    .build());
            HarnessAgent minimalBot = factory.getOrCreateAgent("minimal-bot");
            assertFalse(
                    minimalBot.getToolkit().getToolNames().contains("execute"),
                    "Shell tool must stay disabled by default when not in allowedTools");
            assertTrue(
                    minimalBot.getToolkit().getToolNames().stream()
                            .noneMatch(t -> t.toLowerCase().contains("shell")),
                    "Shell tool must stay disabled by default when not in allowedTools");

            // Cached reuse for identical profile
            assertSame(analyst, factory.getOrCreateAgent("research-analyst"));

            RuntimeContext sessionA =
                    RuntimeContext.builder().sessionId("sess-a").build();
            RuntimeContext sessionB =
                    RuntimeContext.builder().sessionId("sess-b").build();

            Msg turn1 = analyst.call("first question", sessionA).block();
            assertNotNull(turn1);
            assertTrue(turn1.getTextContent().contains("turns=1"));

            Msg turn2 = analyst.call("follow-up question", sessionA).block();
            assertNotNull(turn2);
            assertTrue(turn2.getTextContent().contains("turns=2"));

            // Independent session should start clean
            Msg otherSessionTurn = analyst.call("isolated question", sessionB).block();
            assertNotNull(otherSessionTurn);
            assertTrue(otherSessionTurn.getTextContent().contains("turns=1"));

            // System prompt includes persona details
            assertTrue(seenHistories.get(0).stream()
                    .anyMatch(m ->
                            m.getRole() == MsgRole.SYSTEM && m.getTextContent().contains("研究分析师")));

            // Updating profile invalidates and rebuilds cached HarnessAgent
            DigitalEmployeeProfile updated = registry.findById("research-analyst").orElseThrow().toBuilder()
                    .model("custom-pro-model")
                    .build();
            registry.save(updated);

            HarnessAgent rebuilt = factory.getOrCreateAgent("research-analyst");
            assertNotSame(analyst, rebuilt);
            assertEquals("custom-pro-model", rebuilt.getModel().getModelName());
        }
    }

    @Test
    void rejectsDisabledUnknownAndPathTraversalProfiles() {
        InMemoryDigitalEmployeeRegistry registry = new InMemoryDigitalEmployeeRegistry();
        registry.save(DigitalEmployeeProfile.builder()
                .employeeId("disabled-bot")
                .name("Disabled Bot")
                .enabled(false)
                .build());
        registry.save(DigitalEmployeeProfile.builder()
                .employeeId("escaping-bot")
                .name("Escaping Bot")
                .workspaceDir("../../etc")
                .enabled(true)
                .build());

        WakerRuntimeProperties properties = new WakerRuntimeProperties(tempDir.toString(), "test-model", 2);
        WakerLlmModelFactory unusedModelFactory = modelName -> new Model() {
            @Override
            public Flux<ChatResponse> stream(List<Msg> messages, List<ToolSchema> tools, GenerateOptions options) {
                return Flux.empty();
            }

            @Override
            public String getModelName() {
                return "test-model";
            }
        };

        try (DigitalEmployeeAgentFactory factory = new DigitalEmployeeAgentFactory(
                registry,
                unusedModelFactory,
                properties,
                new InMemoryAgentStateStore(),
                new AgentScopeStudioLifecycle(properties.studio()))) {
            WakerException missing = assertThrows(WakerException.class, () -> factory.createAgent("non-existent"));
            assertEquals("EMPLOYEE_NOT_FOUND", missing.code());

            WakerException disabled = assertThrows(WakerException.class, () -> factory.createAgent("disabled-bot"));
            assertEquals("EMPLOYEE_DISABLED", disabled.code());

            WakerException traversal = assertThrows(WakerException.class, () -> factory.createAgent("escaping-bot"));
            assertEquals("WORKSPACE_PATH_TRAVERSAL", traversal.code());
        }
    }

    @Test
    void injectsProgressiveSkillsAndAuthorizedMcpToolsWithoutBreakingDefaultIsolation() throws Exception {
        Path skillsRoot = tempDir.resolve("skills");
        Path sqlAuditDir = skillsRoot.resolve("sql-audit");
        Files.createDirectories(sqlAuditDir.resolve("references"));
        Files.writeString(
                sqlAuditDir.resolve("SKILL.md"),
                """
                        ---
                        name: sql-audit
                        description: Analyze SQL migrations safely
                        category: database
                        tags: [sql, safety]
                        ---
                        FULL_SECRET_SKILL_BODY_CHECK_INDEXES
                        """,
                StandardCharsets.UTF_8);
        Files.writeString(
                sqlAuditDir.resolve("references/guide.md"), "Use concurrent indexes.", StandardCharsets.UTF_8);

        Path secretDir = skillsRoot.resolve("secret-skill");
        Files.createDirectories(secretDir);
        Files.writeString(
                secretDir.resolve("SKILL.md"),
                """
                        ---
                        name: secret-skill
                        description: Restricted skill
                        ---
                        RESTRICTED_BODY
                        """,
                StandardCharsets.UTF_8);

        SkillCatalog skillCatalog = SkillCatalog.fromRoots(List.of(new SkillCatalog.SkillRoot("shared", skillsRoot)));

        McpTaskLeaseManager leaseManager = new McpTaskLeaseManager(Clock.systemUTC(), Duration.ofMinutes(5));
        McpClientManager.McpClientFactory mockMcpFactory = (cfg, headers, env) -> new McpClientWrapper(cfg.name()) {
            @Override
            public Mono<Void> initialize() {
                return Mono.fromRunnable(() -> this.initialized = true);
            }

            @Override
            public Mono<List<McpSchema.Tool>> listTools() {
                return Mono.just(List.of(
                        McpSchema.Tool.builder()
                                .name("search_code")
                                .description("Search code")
                                .inputSchema(new McpSchema.JsonSchema(
                                        "object", Map.of("q", Map.of("type", "string")), List.of(), true, null, null))
                                .build(),
                        McpSchema.Tool.builder()
                                .name("delete_repo")
                                .description("Delete repo")
                                .inputSchema(new McpSchema.JsonSchema("object", Map.of(), List.of(), true, null, null))
                                .build()));
            }

            @Override
            public Mono<McpSchema.CallToolResult> callTool(String name, Map<String, Object> arguments) {
                return Mono.just(new McpSchema.CallToolResult("mcp-ok:" + name + ":" + arguments.get("q"), false));
            }

            @Override
            public Mono<McpSchema.CallToolResult> callTool(
                    String name, Map<String, Object> arguments, Map<String, Object> meta) {
                return callTool(name, arguments);
            }

            @Override
            public void close() {
                this.initialized = false;
            }
        };

        try (McpClientManager mcpManager = new McpClientManager(
                new McpOAuthTokenStore(),
                leaseManager,
                mockMcpFactory,
                null,
                key -> null,
                Clock.systemUTC(),
                Duration.ofMinutes(5),
                Duration.ofMinutes(10))) {

            mcpManager.registerServer(McpServerConfig.builder()
                    .name("github")
                    .transport(McpServerConfig.Transport.STREAMABLE_HTTP)
                    .url("https://mcp.example.com/github")
                    .build());

            InMemoryDigitalEmployeeRegistry registry = new InMemoryDigitalEmployeeRegistry();
            registry.save(DigitalEmployeeProfile.builder()
                    .employeeId("isolated-bot")
                    .name("Isolated Bot")
                    .role("Zero-Privilege Helper")
                    .enabled(true)
                    .build());
            registry.save(DigitalEmployeeProfile.builder()
                    .employeeId("ops-mcp-bot")
                    .name("Ops MCP Bot")
                    .role("Database & Repo Auditor")
                    .skills(List.of("sql-audit"))
                    .allowedTools(List.of("mcp:github:search_code"))
                    .enabled(true)
                    .build());

            CopyOnWriteArrayList<List<Msg>> seenHistories = new CopyOnWriteArrayList<>();
            PriorityLlmLimiter limiter = new PriorityLlmLimiter(2);
            WakerLlmModelFactory modelFactory = modelName -> new PriorityGuardedModel(
                    new Model() {
                        @Override
                        public Flux<ChatResponse> stream(
                                List<Msg> messages, List<ToolSchema> tools, GenerateOptions options) {
                            seenHistories.add(List.copyOf(messages));
                            return Flux.just(ChatResponse.builder()
                                    .content(List.of(
                                            TextBlock.builder().text("done").build()))
                                    .finishReason("stop")
                                    .build());
                        }

                        @Override
                        public String getModelName() {
                            return "test-model";
                        }
                    },
                    limiter,
                    2000L,
                    true,
                    LlmMetricsRecorder.noop(limiter));

            WakerRuntimeProperties properties =
                    new WakerRuntimeProperties(tempDir.resolve("ws").toString(), "test-model", 2);

            try (DigitalEmployeeAgentFactory factory = new DigitalEmployeeAgentFactory(
                    registry,
                    modelFactory,
                    properties,
                    new InMemoryAgentStateStore(),
                    new AgentScopeStudioLifecycle(properties.studio()),
                    mcpManager,
                    skillCatalog)) {

                // Isolated employee without allowedTools/skills remains isolated (no shell, no MCP, no skills)
                HarnessAgent isolatedBot = factory.getOrCreateAgent("isolated-bot");
                Set<String> isolatedTools = isolatedBot.getToolkit().getToolNames();
                assertFalse(isolatedTools.contains("execute"));
                assertTrue(isolatedTools.stream().noneMatch(t -> t.toLowerCase().contains("shell")));
                assertFalse(isolatedTools.contains("search_code"));
                assertFalse(isolatedTools.contains("describe_skill"));

                // Default research-analyst still has no unauthorized MCP tools or unrelated test skills
                HarnessAgent defaultAnalyst = factory.getOrCreateAgent("research-analyst");
                Set<String> analystTools = defaultAnalyst.getToolkit().getToolNames();
                assertFalse(analystTools.contains("search_code"));
                assertFalse(analystTools.contains("describe_skill"));

                // Empowered employee receives progressive skill index + authorized MCP tools
                HarnessAgent bot = factory.getOrCreateAgent("ops-mcp-bot");
                Set<String> botTools = bot.getToolkit().getToolNames();
                assertTrue(botTools.contains("describe_skill"));
                assertTrue(botTools.contains("read_skill_file"));
                assertTrue(botTools.contains("search_code"));
                assertFalse(botTools.contains("delete_repo"), "Unauthorized MCP tool must be filtered out");
                assertTrue(botTools.stream().noneMatch(t -> t.toLowerCase().contains("shell")));
                assertEquals(1, leaseManager.activeLeaseCount(McpClientManager.poolKey("github", "ops-mcp-bot")));

                // Verify system prompt contains lightweight skill index but NOT full skill body
                bot.call("hello", RuntimeContext.builder().sessionId("s1").build())
                        .block();
                String systemText = seenHistories.get(0).stream()
                        .filter(m -> m.getRole() == MsgRole.SYSTEM)
                        .map(Msg::getTextContent)
                        .findFirst()
                        .orElse("");
                assertTrue(systemText.contains("sql-audit"));
                assertTrue(systemText.contains("Analyze SQL migrations safely"));
                assertFalse(systemText.contains("FULL_SECRET_SKILL_BODY_CHECK_INDEXES"));
                assertFalse(systemText.contains("secret-skill"));

                // On-demand describe_skill loads full body
                ToolResultBlock describeResult = bot.getToolkit()
                        .callTool(ToolCallParam.builder()
                                .toolUseBlock(ToolUseBlock.builder()
                                        .id("tc-1")
                                        .name("describe_skill")
                                        .input(Map.of("skillName", "sql-audit"))
                                        .build())
                                .input(Map.of("skillName", "sql-audit"))
                                .build())
                        .block();
                assertTrue(((TextBlock) describeResult.getOutput().get(0))
                        .getText()
                        .contains("FULL_SECRET_SKILL_BODY_CHECK_INDEXES"));

                // On-demand read_skill_file loads safe auxiliary file and rejects traversal
                ToolResultBlock auxReadResult = bot.getToolkit()
                        .callTool(ToolCallParam.builder()
                                .toolUseBlock(ToolUseBlock.builder()
                                        .id("tc-1b")
                                        .name("read_skill_file")
                                        .input(Map.of("skillName", "sql-audit", "relativePath", "references/guide.md"))
                                        .build())
                                .input(Map.of("skillName", "sql-audit", "relativePath", "references/guide.md"))
                                .build())
                        .block();
                assertTrue(
                        ((TextBlock) auxReadResult.getOutput().get(0)).getText().contains("Use concurrent indexes."));

                ToolResultBlock auxTraversalResult = bot.getToolkit()
                        .callTool(ToolCallParam.builder()
                                .toolUseBlock(ToolUseBlock.builder()
                                        .id("tc-1c")
                                        .name("read_skill_file")
                                        .input(Map.of(
                                                "skillName", "sql-audit", "relativePath", "../secret-skill/SKILL.md"))
                                        .build())
                                .input(Map.of("skillName", "sql-audit", "relativePath", "../secret-skill/SKILL.md"))
                                .build())
                        .block();
                assertTrue(((TextBlock) auxTraversalResult.getOutput().get(0))
                        .getText()
                        .toLowerCase()
                        .contains("traversal"));

                // Unauthorized skill blocked on describe_skill
                ToolResultBlock forbiddenResult = bot.getToolkit()
                        .callTool(ToolCallParam.builder()
                                .toolUseBlock(ToolUseBlock.builder()
                                        .id("tc-2")
                                        .name("describe_skill")
                                        .input(Map.of("skillName", "secret-skill"))
                                        .build())
                                .input(Map.of("skillName", "secret-skill"))
                                .build())
                        .block();
                assertTrue(((TextBlock) forbiddenResult.getOutput().get(0))
                        .getText()
                        .toLowerCase()
                        .contains("not authorized"));

                // Authorized MCP tool invocation works
                ToolResultBlock mcpResult = bot.getToolkit()
                        .callTool(ToolCallParam.builder()
                                .toolUseBlock(ToolUseBlock.builder()
                                        .id("tc-3")
                                        .name("search_code")
                                        .input(Map.of("q", "agent"))
                                        .build())
                                .input(Map.of("q", "agent"))
                                .build())
                        .block();
                assertTrue(((TextBlock) mcpResult.getOutput().get(0)).getText().contains("mcp-ok:search_code:agent"));

                // Evicting agent releases its MCP lease
                factory.evictAgent("ops-mcp-bot");
                assertEquals(0, leaseManager.activeLeaseCount(McpClientManager.poolKey("github", "ops-mcp-bot")));
            }
        }
    }
}
