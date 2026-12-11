package com.waker.knowledge.config;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.Mockito.mock;

import com.fasterxml.jackson.databind.JsonNode;
import com.waker.common.json.JsonUtils;
import com.waker.knowledge.KnowledgeGateway;
import com.waker.knowledge.memory.DeerMemService;
import com.waker.knowledge.memory.InMemoryMemoryRepository;
import com.waker.knowledge.memory.MemoryExtractor;
import com.waker.knowledge.rag.CompositeKnowledgeGateway;
import com.waker.knowledge.rag.KnowledgeContracts;
import com.waker.knowledge.rag.KnowledgeScopeValidator;
import com.waker.knowledge.rag.KnowledgeSourceFormatter;
import com.waker.knowledge.rag.LightRagProvider;
import com.waker.knowledge.rag.ProjectDocumentKnowledgeProvider;
import com.waker.knowledge.rag.RagFlowProvider;
import com.waker.knowledge.support.InMemoryProjectDocumentRepository;
import com.waker.knowledge.support.InMemoryProjectRepository;
import com.waker.knowledge.tool.KnowledgeToolFactory;
import com.waker.knowledge.tool.WakerKnowledgeTools;
import com.waker.storage.memory.MemoryRepository;
import com.waker.storage.project.ProjectDocumentRecord;
import com.waker.storage.project.ProjectDocumentRepository;
import com.waker.storage.project.ProjectRecord;
import com.waker.storage.project.ProjectRepository;
import io.agentscope.core.message.ContentBlock;
import io.agentscope.core.message.TextBlock;
import io.agentscope.core.message.ToolResultBlock;
import io.agentscope.core.message.ToolUseBlock;
import io.agentscope.core.tool.ToolCallParam;
import io.agentscope.core.tool.Toolkit;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.jupiter.api.Test;
import org.springframework.boot.autoconfigure.AutoConfigurations;
import org.springframework.boot.test.context.runner.ApplicationContextRunner;

class KnowledgeAutoConfigurationAndToolsTest {

    private final ApplicationContextRunner contextRunner = new ApplicationContextRunner()
            .withConfiguration(AutoConfigurations.of(WakerKnowledgeAutoConfiguration.class));

    @Test
    void wiresDefaultFallbackBeansWithoutDatabaseAndRespectsProperties() {
        contextRunner
                .withPropertyValues(
                        "waker.knowledge.ragflow.enabled=true",
                        "waker.knowledge.ragflow.base-url=https://ragflow.example.test",
                        "waker.knowledge.ragflow.api-key=test-ragflow-key",
                        "waker.knowledge.lightrag.enabled=true",
                        "waker.knowledge.lightrag.base-url=https://lightrag.example.test",
                        "waker.knowledge.lightrag.default-mode=global",
                        "waker.knowledge.source.max-chars-per-hit=600",
                        "waker.knowledge.source.max-total-chars=4000",
                        "waker.knowledge.memory.max-facts-per-scope=25",
                        "waker.knowledge.memory.default-half-life-days=45.0")
                .run(ctx -> {
                    assertInstanceOf(InMemoryMemoryRepository.class, ctx.getBean(MemoryRepository.class));
                    assertInstanceOf(CompositeKnowledgeGateway.class, ctx.getBean(KnowledgeGateway.class));
                    assertNotNull(ctx.getBean(KnowledgeScopeValidator.class));
                    assertNotNull(ctx.getBean(KnowledgeSourceFormatter.class));
                    assertNotNull(ctx.getBean(DeerMemService.class));
                    assertNotNull(ctx.getBean(MemoryExtractor.class));
                    assertNotNull(ctx.getBean(WakerKnowledgeTools.class));
                    assertNotNull(ctx.getBean(KnowledgeToolFactory.class));

                    RagFlowProvider ragFlow = ctx.getBean(RagFlowProvider.class);
                    LightRagProvider lightRag = ctx.getBean(LightRagProvider.class);
                    assertTrue(ragFlow.isEnabled());
                    assertTrue(lightRag.isEnabled());

                    WakerKnowledgeProperties props = ctx.getBean(WakerKnowledgeProperties.class);
                    assertTrue(props.isEnabled());
                    assertEquals(600, props.source().maxCharsPerHit());
                    assertEquals(4000, props.source().maxTotalChars());
                    assertEquals(25, props.memory().maxFactsPerScope());
                    assertEquals(45.0, props.memory().defaultHalfLifeDays());
                });
    }

    @Test
    void respectsCustomRepositoryBeansAndDisabledToggle() {
        MemoryRepository customMemRepo = mock(MemoryRepository.class);
        ProjectRepository customProjRepo = mock(ProjectRepository.class);
        ProjectDocumentRepository customDocRepo = mock(ProjectDocumentRepository.class);

        contextRunner
                .withBean(MemoryRepository.class, () -> customMemRepo)
                .withBean(ProjectRepository.class, () -> customProjRepo)
                .withBean(ProjectDocumentRepository.class, () -> customDocRepo)
                .run(ctx -> {
                    assertEquals(customMemRepo, ctx.getBean(MemoryRepository.class));
                    assertTrue(
                            ctx.getBean(ProjectDocumentKnowledgeProvider.class).isEnabled());
                });

        contextRunner
                .withPropertyValues("waker.knowledge.enabled=false")
                .run(ctx -> assertFalse(ctx.containsBean("compositeKnowledgeGateway")));
    }

    @Test
    void shouldRegisterAndInvokeAgentScopeToolkitToolsEndToEnd() {
        InMemoryProjectRepository projectRepo = new InMemoryProjectRepository();
        InMemoryProjectDocumentRepository docRepo = new InMemoryProjectDocumentRepository();
        Instant now = Instant.parse("2026-12-11T10:00:00Z");
        projectRepo.create(new ProjectRecord("p-s07", "u-1", "S07 Knowledge", "", "", false, true, "{}", now, now));
        docRepo.create(new ProjectDocumentRecord(
                "doc-1",
                "p-s07",
                "u-1",
                "AgentScope Toolkit Guide",
                512,
                "sha-doc1",
                "text/markdown",
                "docs/toolkit.md",
                null,
                "Use @Tool and @ToolParam with Toolkit.registerTool; contact dev@corp.example or sk-live-secret123456",
                null,
                "upload",
                "toolkit.md",
                null,
                null,
                null,
                now,
                now));

        KnowledgeScopeValidator validator = new KnowledgeScopeValidator(projectRepo);
        ProjectDocumentKnowledgeProvider docProvider = new ProjectDocumentKnowledgeProvider(docRepo, projectRepo);
        KnowledgeSourceFormatter formatter = new KnowledgeSourceFormatter();

        try (CompositeKnowledgeGateway gateway =
                        new CompositeKnowledgeGateway(validator, List.of(docProvider), formatter);
                DeerMemService memService = new DeerMemService(
                        new InMemoryMemoryRepository(), projectRepo, new MemoryExtractor(), 20, 30.0)) {

            KnowledgeToolFactory toolFactory = new KnowledgeToolFactory(gateway, memService);
            AtomicReference<List<KnowledgeContracts.KnowledgeSource>> sourceSink = new AtomicReference<>();

            Toolkit toolkit = new Toolkit();
            toolFactory.registerBoundToolsInto(
                    toolkit,
                    "u-1",
                    "knowledge-assistant",
                    "p-s07",
                    KnowledgeContracts.KnowledgeScope.of("u-1", "p-s07", null, List.of(), Set.of("project_document")),
                    sourceSink::set);

            assertEquals(
                    Set.of("knowledge_search", "memory_search", "memory_save", "memory_promote"),
                    toolkit.getToolNames());
            assertEquals(4, toolkit.getToolSchemas().size());

            // 1. Invoke knowledge_search via AgentScope Toolkit
            String searchResult =
                    invokeTool(toolkit, "call-1", "knowledge_search", Map.of("query", "AgentScope Toolkit", "topK", 3));
            assertTrue(searchResult.contains("AgentScope Toolkit Guide"));
            assertFalse(searchResult.contains("sk-live-secret123456"));
            assertFalse(searchResult.contains("dev@corp.example"));
            assertTrue(searchResult.contains("[REDACTED]"));
            assertTrue(searchResult.contains("[REDACTED_EMAIL]"));
            assertNotNull(sourceSink.get());
            assertEquals(1, sourceSink.get().size());

            // 2. Invoke memory_save (global memory) via AgentScope Toolkit
            String saveResult = invokeTool(
                    toolkit,
                    "call-2",
                    "memory_save",
                    Map.of("factText", "Prefer deterministic mock HTTP transport in tests", "confidence", 0.92));
            JsonNode savedNode = JsonUtils.readTree(saveResult);
            String savedMemoryId = savedNode.path("id").asText();
            assertEquals("global", savedNode.path("scope").asText());
            assertFalse(savedMemoryId.isBlank());

            // 3. Invoke memory_search via AgentScope Toolkit
            String memSearchResult =
                    invokeTool(toolkit, "call-3", "memory_search", Map.of("query", "mock HTTP transport", "topK", 5));
            JsonNode searchJson = JsonUtils.readTree(memSearchResult);
            assertEquals(1, searchJson.path("count").asInt());
            assertTrue(
                    searchJson.path("memories").get(0).path("factText").asText().contains("mock HTTP transport"));

            // 4. Invoke memory_promote via AgentScope Toolkit
            String promoteResult = invokeTool(toolkit, "call-4", "memory_promote", Map.of("memoryId", savedMemoryId));
            JsonNode promotedJson = JsonUtils.readTree(promoteResult);
            assertEquals("project", promotedJson.path("scope").asText());
            assertEquals("p-s07", promotedJson.path("projectId").asText());

            // 5. Cross-user impersonation attempt via bound Toolkit tool is denied
            String crossUserAttempt = invokeTool(
                    toolkit, "call-5", "knowledge_search", Map.of("query", "Toolkit", "userId", "attacker-u2"));
            assertTrue(crossUserAttempt.contains("Error") || crossUserAttempt.contains("Cross-user"));

            // 6. Disabled scope omits knowledge_search while preserving memory tools
            Toolkit disabledKbToolkit = new Toolkit();
            KnowledgeContracts.KnowledgeScope disabledScope = new KnowledgeContracts.KnowledgeScope(
                    "u-1", "u-1", "p-s07", null, List.of(), Map.of(), Set.of(), KnowledgeContracts.ScopeMode.DISABLED);
            toolFactory.registerBoundToolsInto(
                    disabledKbToolkit, "u-1", "knowledge-assistant", "p-s07", disabledScope, null);
            assertFalse(disabledKbToolkit.getToolNames().contains("knowledge_search"));
            assertEquals(Set.of("memory_search", "memory_save", "memory_promote"), disabledKbToolkit.getToolNames());
        }
    }

    private static String invokeTool(Toolkit toolkit, String callId, String name, Map<String, Object> input) {
        ToolUseBlock useBlock = new ToolUseBlock(callId, name, input);
        ToolCallParam param =
                ToolCallParam.builder().toolUseBlock(useBlock).input(input).build();
        ToolResultBlock result = toolkit.callTool(param).block();
        assertNotNull(result);
        StringBuilder sb = new StringBuilder();
        for (ContentBlock block : result.getOutput()) {
            if (block instanceof TextBlock textBlock) {
                sb.append(textBlock.getText());
            }
        }
        return sb.toString();
    }
}
