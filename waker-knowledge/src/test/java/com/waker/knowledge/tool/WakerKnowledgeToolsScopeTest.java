package com.waker.knowledge.tool;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.waker.knowledge.memory.DeerMemService;
import com.waker.knowledge.memory.InMemoryMemoryRepository;
import com.waker.knowledge.memory.MemoryExtractor;
import com.waker.knowledge.rag.CompositeKnowledgeGateway;
import com.waker.knowledge.rag.KnowledgeContracts;
import com.waker.knowledge.rag.KnowledgeProvider;
import com.waker.knowledge.rag.KnowledgeScopeValidator;
import com.waker.knowledge.rag.KnowledgeSourceFormatter;
import com.waker.knowledge.rag.ProjectDocumentKnowledgeProvider;
import com.waker.knowledge.support.InMemoryProjectDocumentRepository;
import com.waker.knowledge.support.InMemoryProjectRepository;
import com.waker.storage.project.ProjectDocumentRecord;
import com.waker.storage.project.ProjectRecord;
import io.agentscope.core.agent.RuntimeContext;
import io.agentscope.core.message.TextBlock;
import io.agentscope.core.message.ToolResultBlock;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.Test;

class WakerKnowledgeToolsScopeTest {

    @Test
    void enforcesDisabledAndSelectedConversationKnowledgeScopes() {
        InMemoryProjectRepository projectRepo = new InMemoryProjectRepository();
        InMemoryProjectDocumentRepository docRepo = new InMemoryProjectDocumentRepository();
        Instant now = Instant.parse("2026-12-12T04:00:00Z");

        projectRepo.create(
                new ProjectRecord("proj-alpha", "u-1", "Alpha Project", "", "", false, true, "{}", now, now));
        projectRepo.create(new ProjectRecord("proj-beta", "u-1", "Beta Project", "", "", false, true, "{}", now, now));
        docRepo.create(doc("doc-a", "proj-alpha", "u-1", "Alpha Architecture", "Alpha latency budget is 42ms", now));
        docRepo.create(doc("doc-b", "proj-beta", "u-1", "Beta Architecture", "Beta latency budget is 99ms", now));

        AtomicInteger externalCalls = new AtomicInteger(0);
        KnowledgeProvider stubRagFlow = new KnowledgeProvider() {
            @Override
            public String providerName() {
                return "ragflow";
            }

            @Override
            public KnowledgeContracts.ProviderType providerType() {
                return KnowledgeContracts.ProviderType.RAGFLOW;
            }

            @Override
            public List<KnowledgeContracts.RetrievalHit> retrieve(KnowledgeContracts.KnowledgeQuery query) {
                externalCalls.incrementAndGet();
                List<String> corpora = query.scope().allowedCorpusIds();
                if (!corpora.isEmpty() && !corpora.contains("ds-ext-1")) {
                    return List.of();
                }
                return List.of(new KnowledgeContracts.RetrievalHit(
                        "ext-hit-1",
                        KnowledgeContracts.ProviderType.RAGFLOW,
                        "ragflow",
                        "ds-ext-1",
                        "ext-doc-1",
                        "External SLA Manual",
                        "https://kb.example.test/sla",
                        "External RAGFlow latency budget is 15ms",
                        0.95,
                        Map.of("dataset_id", "ds-ext-1")));
            }
        };

        KnowledgeScopeValidator validator = new KnowledgeScopeValidator(projectRepo);
        ProjectDocumentKnowledgeProvider docProvider = new ProjectDocumentKnowledgeProvider(docRepo, projectRepo);
        KnowledgeSourceFormatter formatter = new KnowledgeSourceFormatter();

        try (CompositeKnowledgeGateway gateway =
                        new CompositeKnowledgeGateway(validator, List.of(docProvider, stubRagFlow), formatter);
                DeerMemService memService = new DeerMemService(
                        new InMemoryMemoryRepository(), projectRepo, new MemoryExtractor(), 20, 30.0)) {
            WakerKnowledgeTools tools = new WakerKnowledgeTools(gateway, memService);

            // 1. Disabled mode blocks all retrieval without calling providers
            RuntimeContext disabledCtx = RuntimeContext.builder()
                    .userId("u-1")
                    .sessionId("thr-1")
                    .put(WakerKnowledgeTools.CTX_KEY_KNOWLEDGE_SCOPE_MODE, "disabled")
                    .build();
            String disabledText =
                    textOf(tools.knowledgeSearch("latency budget", null, "proj-alpha", null, null, 5, disabledCtx));
            assertTrue(disabledText.contains("disabled"));
            assertEquals(0, externalCalls.get());

            // 2. Selected projectIds only: queries selected project documents and never calls external RAGFlow
            RuntimeContext selectedProjCtx = RuntimeContext.builder()
                    .userId("u-1")
                    .sessionId("thr-1")
                    .put(WakerKnowledgeTools.CTX_KEY_KNOWLEDGE_SCOPE_MODE, "selected")
                    .put(WakerKnowledgeTools.CTX_KEY_KNOWLEDGE_PROJECT_IDS, List.of("proj-alpha"))
                    .put(WakerKnowledgeTools.CTX_KEY_KNOWLEDGE_DATASET_IDS, List.of())
                    .build();
            String projOnlyText =
                    textOf(tools.knowledgeSearch("latency budget", null, null, null, null, 5, selectedProjCtx));
            assertTrue(projOnlyText.contains("42ms"), "Expected proj-alpha doc: " + projOnlyText);
            assertFalse(projOnlyText.contains("99ms"), "Must exclude unselected proj-beta: " + projOnlyText);
            assertFalse(projOnlyText.contains("15ms"), "Must exclude unselected external dataset: " + projOnlyText);
            assertEquals(0, externalCalls.get());

            // 3. Selected multiple projects
            RuntimeContext multiProjCtx = RuntimeContext.builder()
                    .userId("u-1")
                    .sessionId("thr-1")
                    .put(WakerKnowledgeTools.CTX_KEY_KNOWLEDGE_SCOPE_MODE, "selected")
                    .put(WakerKnowledgeTools.CTX_KEY_KNOWLEDGE_PROJECT_IDS, List.of("proj-alpha", "proj-beta"))
                    .build();
            String multiProjText =
                    textOf(tools.knowledgeSearch("latency budget", null, null, null, null, 5, multiProjCtx));
            assertTrue(multiProjText.contains("42ms"));
            assertTrue(multiProjText.contains("99ms"));
            assertEquals(0, externalCalls.get());

            // 4. Selected external dataset only: excludes project docs
            RuntimeContext datasetOnlyCtx = RuntimeContext.builder()
                    .userId("u-1")
                    .sessionId("thr-1")
                    .put(WakerKnowledgeTools.CTX_KEY_KNOWLEDGE_SCOPE_MODE, "selected")
                    .put(WakerKnowledgeTools.CTX_KEY_KNOWLEDGE_DATASET_IDS, List.of("ds-ext-1"))
                    .build();
            String dsOnlyText =
                    textOf(tools.knowledgeSearch("latency budget", null, "proj-alpha", null, null, 5, datasetOnlyCtx));
            assertTrue(dsOnlyText.contains("15ms"), "Expected ds-ext-1 result: " + dsOnlyText);
            assertFalse(dsOnlyText.contains("42ms"), "Must exclude unselected project docs: " + dsOnlyText);
            assertEquals(1, externalCalls.get());

            // 5. Combined selected project + external dataset
            RuntimeContext combinedCtx = RuntimeContext.builder()
                    .userId("u-1")
                    .sessionId("thr-1")
                    .put(WakerKnowledgeTools.CTX_KEY_KNOWLEDGE_SCOPE_MODE, "selected")
                    .put(WakerKnowledgeTools.CTX_KEY_KNOWLEDGE_PROJECT_IDS, List.of("proj-beta"))
                    .put(WakerKnowledgeTools.CTX_KEY_KNOWLEDGE_DATASET_IDS, List.of("ds-ext-1"))
                    .build();
            String combinedText =
                    textOf(tools.knowledgeSearch("latency budget", null, null, null, null, 5, combinedCtx));
            assertTrue(combinedText.contains("99ms"), "Expected proj-beta hit: " + combinedText);
            assertTrue(combinedText.contains("15ms"), "Expected ds-ext-1 hit: " + combinedText);
            assertFalse(combinedText.contains("42ms"), "Must exclude unselected proj-alpha: " + combinedText);

            // 6. Selected with empty selections returns safely without fallback to all
            RuntimeContext emptySelectedCtx = RuntimeContext.builder()
                    .userId("u-1")
                    .sessionId("thr-1")
                    .put(WakerKnowledgeTools.CTX_KEY_KNOWLEDGE_SCOPE_MODE, "selected")
                    .build();
            String emptySelectedText = textOf(
                    tools.knowledgeSearch("latency budget", null, "proj-alpha", null, null, 5, emptySelectedCtx));
            assertTrue(emptySelectedText.contains("No knowledge sources are selected"));

            // 7. All scope without bound projectId hits all active user projects + external datasets (and isolates
            // other users)
            projectRepo.create(new ProjectRecord(
                    "proj-other", "u-other", "Other User Project", "", "", false, true, "{}", now, now));
            docRepo.create(
                    doc("doc-other", "proj-other", "u-other", "Other Secret", "Other latency budget is 777ms", now));

            RuntimeContext allScopeCtx = RuntimeContext.builder()
                    .userId("u-1")
                    .sessionId("thr-all")
                    .put(WakerKnowledgeTools.CTX_KEY_KNOWLEDGE_SCOPE_MODE, "all")
                    .build();
            String allScopeText =
                    textOf(tools.knowledgeSearch("latency budget", null, null, null, null, 10, allScopeCtx));
            assertTrue(allScopeText.contains("42ms"), "Expected proj-alpha doc in ALL scope: " + allScopeText);
            assertTrue(allScopeText.contains("99ms"), "Expected proj-beta doc in ALL scope: " + allScopeText);
            assertTrue(allScopeText.contains("15ms"), "Expected external dataset in ALL scope: " + allScopeText);
            assertFalse(allScopeText.contains("777ms"), "Must never leak other user's project doc: " + allScopeText);
        }
    }

    private static ProjectDocumentRecord doc(
            String id, String projectId, String userId, String name, String summary, Instant now) {
        return new ProjectDocumentRecord(
                id,
                projectId,
                userId,
                name,
                256,
                "sha-" + id,
                "text/markdown",
                "docs/" + id + ".md",
                null,
                summary,
                null,
                "upload",
                name,
                null,
                null,
                null,
                now,
                now);
    }

    private static String textOf(ToolResultBlock block) {
        return block.getOutput().stream()
                .filter(TextBlock.class::isInstance)
                .map(b -> ((TextBlock) b).getText())
                .reduce("", (a, b) -> a + b);
    }
}
