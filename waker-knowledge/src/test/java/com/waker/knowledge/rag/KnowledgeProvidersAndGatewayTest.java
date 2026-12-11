package com.waker.knowledge.rag;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import com.fasterxml.jackson.databind.JsonNode;
import com.waker.common.error.ErrorCode;
import com.waker.common.error.WakerException;
import com.waker.common.json.JsonUtils;
import com.waker.knowledge.KnowledgeGateway;
import com.waker.knowledge.support.InMemoryProjectDocumentRepository;
import com.waker.knowledge.support.InMemoryProjectRepository;
import com.waker.storage.project.ProjectDocumentRecord;
import com.waker.storage.project.ProjectRecord;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.net.http.HttpTimeoutException;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.Set;
import org.junit.jupiter.api.Test;

class KnowledgeProvidersAndGatewayTest {

    @Test
    @SuppressWarnings("unchecked")
    void shouldQueryRagFlowViaInjectableHttpClientAndHandleErrorsSafely() throws Exception {
        HttpClient mockHttpClient = mock(HttpClient.class);
        HttpResponse<String> okResponse = mock(HttpResponse.class);
        when(okResponse.statusCode()).thenReturn(200);
        when(okResponse.body())
                .thenReturn(
                        """
                        {
                          "code": 0,
                          "data": {
                            "chunks": [
                              {
                                "id": "chunk-1",
                                "content": "Waker uses AgentScope HarnessAgent with Redis state persistence.",
                                "dataset_id": "ds-arch",
                                "document_id": "doc-101",
                                "document_keyword": "Waker Architecture",
                                "url": "https://docs.example.test/arch",
                                "similarity": 0.94
                              },
                              {
                                "id": "chunk-leaked",
                                "content": "Cross-corpus chunk that must be filtered out",
                                "dataset_id": "ds-forbidden",
                                "document_id": "doc-999",
                                "document_keyword": "Forbidden",
                                "similarity": 0.99
                              }
                            ]
                          }
                        }
                        """);
        when(mockHttpClient.send(any(HttpRequest.class), any(HttpResponse.BodyHandler.class)))
                .thenReturn(okResponse);

        RagFlowProvider provider = new RagFlowProvider(
                "https://ragflow.example.test", "ragflow-secret-key-xyz", List.of("ds-default"), mockHttpClient);

        KnowledgeContracts.KnowledgeScope scope =
                KnowledgeContracts.KnowledgeScope.of("u1", null, null, List.of("ds-arch"), Set.of());
        List<KnowledgeContracts.RetrievalHit> hits =
                provider.retrieve(KnowledgeContracts.KnowledgeQuery.of("AgentScope architecture", 5, scope));

        assertEquals(1, hits.size());
        assertEquals("ds-arch", hits.get(0).corpusId());
        assertEquals("doc-101", hits.get(0).documentId());
        assertEquals(0.94, hits.get(0).score(), 0.001);

        // Catalog & documents endpoints via transport
        KnowledgeHttpTransport catalogTransport = req -> {
            String path = req.uri().getPath();
            if ("/api/v1/datasets".equals(path)) {
                return new KnowledgeHttpTransport.HttpResponsePayload(
                        200,
                        """
                        {"code":0,"total":1,"data":[{"id":"ds-arch","name":"Architecture","description":"Core docs","document_count":12,"update_date":"2026-12-11"}]}
                        """);
            }
            if ("/api/v1/datasets/ds-arch/documents".equals(path)) {
                return new KnowledgeHttpTransport.HttpResponsePayload(
                        200,
                        """
                        {"code":0,"data":{"total":1,"docs":[{"id":"doc-101","name":"arch.md","type":"md","chunk_count":8,"update_date":"2026-12-11"}]}}
                        """);
            }
            return new KnowledgeHttpTransport.HttpResponsePayload(404, "{\"message\":\"not found\"}");
        };
        RagFlowProvider catalogProvider = new RagFlowProvider(
                "https://ragflow.example.test", "ragflow-secret-key-xyz", List.of("ds-arch"), catalogTransport);
        KnowledgeContracts.RetrievalCatalogPage datasets = catalogProvider.listCorpora(scope, 1, 10, null);
        assertEquals(1, datasets.items().size());
        assertEquals("ds-arch", datasets.items().get(0).id());
        KnowledgeContracts.RetrievalCatalogPage docs = catalogProvider.listDocuments("ds-arch", scope, 1, 10, null);
        assertEquals(1, docs.items().size());
        assertEquals("doc-101", docs.items().get(0).id());

        // HTTP error mapping & secret redaction in error message
        HttpClient errorClient = mock(HttpClient.class);
        HttpResponse<String> unauthorized = mock(HttpResponse.class);
        when(unauthorized.statusCode()).thenReturn(401);
        when(unauthorized.body()).thenReturn("Invalid key ragflow-secret-key-xyz");
        when(errorClient.send(any(HttpRequest.class), any(HttpResponse.BodyHandler.class)))
                .thenReturn(unauthorized);

        RagFlowProvider failingProvider =
                new RagFlowProvider("https://ragflow.example.test", "ragflow-secret-key-xyz", List.of(), errorClient);
        WakerException authEx = assertThrows(
                WakerException.class,
                () -> failingProvider.retrieve(KnowledgeContracts.KnowledgeQuery.of("test", 5, scope)));
        assertEquals(ErrorCode.FORBIDDEN, authEx.errorCode());
        assertFalse(authEx.getMessage().contains("ragflow-secret-key-xyz"));

        // Timeout mapping
        HttpClient timeoutClient = mock(HttpClient.class);
        when(timeoutClient.send(any(HttpRequest.class), any(HttpResponse.BodyHandler.class)))
                .thenThrow(new HttpTimeoutException("timed out"));
        RagFlowProvider timeoutProvider =
                new RagFlowProvider("https://ragflow.example.test", "ragflow-secret-key-xyz", List.of(), timeoutClient);
        WakerException timeoutEx = assertThrows(
                WakerException.class,
                () -> timeoutProvider.retrieve(KnowledgeContracts.KnowledgeQuery.of("test", 5, scope)));
        assertEquals(ErrorCode.UPSTREAM_TIMEOUT, timeoutEx.errorCode());
    }

    @Test
    void shouldQueryLightRagGraphAndVectorModesAndParseResponses() {
        KnowledgeHttpTransport transport = req -> {
            assertEquals("POST", req.method());
            assertEquals("lightrag-secret-key", req.headers().get("X-API-Key"));
            assertEquals("ws-alpha", req.headers().get("LIGHTRAG-WORKSPACE"));
            JsonNode payload = JsonUtils.readTree(req.body());
            String mode = payload.path("mode").asText();
            assertTrue(payload.path("only_need_context").asBoolean());
            assertEquals("ws-alpha", payload.path("workspace_id").asText());

            if ("hybrid".equals(mode)) {
                assertEquals("[\"architecture\"]", payload.path("hl_keywords").toString());
                return new KnowledgeHttpTransport.HttpResponsePayload(
                        200,
                        """
                        {
                          "chunks": [
                            {
                              "document_id": "lg-doc-1",
                              "corpus_id": "ds-graph",
                              "title": "Service Dependency Graph",
                              "file_path": "/home/ops/internal-graph.md",
                              "content": "waker-runtime depends on waker-knowledge and waker-sandbox",
                              "score": 0.91
                            }
                          ]
                        }
                        """);
            }
            return new KnowledgeHttpTransport.HttpResponsePayload(
                    200,
                    """
                    {"response": "Entity relation summary in mode %s"}
                    """
                            .formatted(mode));
        };

        LightRagProvider lightRag = new LightRagProvider(
                true, "https://lightrag.example.test", "lightrag-secret-key", "hybrid", true, 5000L, transport);

        KnowledgeContracts.KnowledgeScope scope =
                KnowledgeContracts.KnowledgeScope.of("u1", null, "ws-alpha", List.of("ds-graph"), Set.of());
        KnowledgeContracts.KnowledgeQuery hybridQuery = new KnowledgeContracts.KnowledgeQuery(
                "module dependencies", 5, scope, "hybrid", Map.of("hl_keywords", List.of("architecture")));

        List<KnowledgeContracts.RetrievalHit> hybridHits = lightRag.retrieve(hybridQuery);
        assertEquals(1, hybridHits.size());
        assertEquals(KnowledgeContracts.ProviderType.LIGHTRAG, hybridHits.get(0).providerType());
        assertEquals("lg-doc-1", hybridHits.get(0).documentId());

        List<KnowledgeContracts.RetrievalHit> entries = lightRag.searchEntries(hybridQuery);
        assertEquals(1, entries.size());
        assertTrue(entries.get(0).content().contains("mode local"));

        List<KnowledgeContracts.RetrievalHit> relations = lightRag.searchRelations(hybridQuery);
        assertEquals(1, relations.size());
        assertTrue(relations.get(0).content().contains("mode global"));
    }

    @Test
    void shouldSearchActiveProjectDocumentsAndRejectCrossUserAccess() {
        InMemoryProjectRepository projectRepo = new InMemoryProjectRepository();
        InMemoryProjectDocumentRepository docRepo = new InMemoryProjectDocumentRepository();
        Instant now = Instant.parse("2026-12-11T10:00:00Z");

        projectRepo.create(new ProjectRecord("p1", "u1", "Waker Core", "", "", false, true, "{}", now, now));
        projectRepo.create(new ProjectRecord("p2", "u2", "Other Project", "", "", false, true, "{}", now, now));

        docRepo.create(new ProjectDocumentRecord(
                "d1",
                "p1",
                "u1",
                "Redis架构设计方案.md",
                1024,
                "sha1",
                "text/markdown",
                "docs/redis.md",
                "docs/redis.md",
                "使用 RedisAgentStateStore 持久化会话状态并支持断点续跑",
                null,
                "upload",
                "redis-spec",
                null,
                null,
                null,
                now,
                now));
        docRepo.create(new ProjectDocumentRecord(
                "d2",
                "p1",
                "u1",
                "已删除的Redis旧文档.md",
                512,
                "sha2",
                "text/markdown",
                "docs/old.md",
                null,
                "Redis old note",
                null,
                "upload",
                "old",
                now,
                "p1",
                "Waker Core",
                now,
                now));

        ProjectDocumentKnowledgeProvider provider = new ProjectDocumentKnowledgeProvider(docRepo, projectRepo);

        KnowledgeContracts.KnowledgeScope u1Scope = KnowledgeContracts.KnowledgeScope.ofProject("u1", "p1");
        List<KnowledgeContracts.RetrievalHit> hits =
                provider.retrieve(KnowledgeContracts.KnowledgeQuery.of("Redis 断点续跑", 5, u1Scope));

        assertEquals(1, hits.size());
        assertEquals("d1", hits.get(0).documentId());
        assertTrue(hits.get(0).content().contains("RedisAgentStateStore"));

        // Cross-user access denied
        KnowledgeContracts.KnowledgeScope crossScope = KnowledgeContracts.KnowledgeScope.ofProject("u1", "p2");
        WakerException ex = assertThrows(
                WakerException.class,
                () -> provider.retrieve(KnowledgeContracts.KnowledgeQuery.of("Redis", 5, crossScope)));
        assertEquals(ErrorCode.FORBIDDEN, ex.errorCode());
    }

    @Test
    void shouldOrchestrate5LayerGatewayWithDedupRerankDegradationAndCompatibilityInterface() {
        InMemoryProjectRepository projectRepo = new InMemoryProjectRepository();
        InMemoryProjectDocumentRepository docRepo = new InMemoryProjectDocumentRepository();
        Instant now = Instant.parse("2026-12-11T10:00:00Z");
        projectRepo.create(new ProjectRecord("p1", "u1", "Proj 1", "", "", false, true, "{}", now, now));
        docRepo.create(new ProjectDocumentRecord(
                "doc-local",
                "p1",
                "u1",
                "Waker Core Overview",
                200,
                "sha-local",
                "text/markdown",
                "spec.md",
                null,
                "Composite gateway orchestrates L1 scope validation and L4 redaction",
                null,
                "upload",
                "spec.md",
                null,
                null,
                null,
                now,
                now));

        ProjectDocumentKnowledgeProvider localProvider = new ProjectDocumentKnowledgeProvider(docRepo, projectRepo);

        RagFlowProvider failingRagFlow = new RagFlowProvider(
                "https://ragflow.example.test",
                "secret-ragflow-token",
                List.of("ds-1"),
                req -> new KnowledgeHttpTransport.HttpResponsePayload(
                        502, "upstream unavailable secret-ragflow-token"));

        LightRagProvider healthyLightRag = new LightRagProvider(
                "https://lightrag.example.test",
                "secret-lightrag-token",
                req -> new KnowledgeHttpTransport.HttpResponsePayload(
                        200,
                        """
                        {
                          "chunks": [
                            {
                              "document_id": "doc-graph-1",
                              "corpus_id": "ds-1",
                              "title": "Graph Spec at /Users/admin/graph.md",
                              "file_path": "/Users/admin/graph.md",
                              "content": "Graph context mentioning sk-live-987654321 and gateway design.",
                              "score": 0.96
                            }
                          ]
                        }
                        """));

        KnowledgeScopeValidator validator = new KnowledgeScopeValidator(projectRepo);
        KnowledgeSourceFormatter formatter =
                new KnowledgeSourceFormatter(800, 8000, 240, List.of("secret-ragflow-token", "secret-lightrag-token"));

        try (CompositeKnowledgeGateway gateway = new CompositeKnowledgeGateway(
                validator, List.of(localProvider, failingRagFlow, healthyLightRag), formatter)) {

            KnowledgeContracts.RetrievalResult result = gateway.retrieve(KnowledgeContracts.KnowledgeQuery.of(
                    "gateway", 5, KnowledgeContracts.KnowledgeScope.ofProject("u1", "p1")));

            // Graceful degradation: failing RagFlow does not crash Local + LightRAG results
            assertEquals(2, result.hits().size());
            assertEquals(1, result.providerErrors().size());
            assertTrue(result.providerErrors().containsKey("ragflow"));
            assertFalse(result.providerErrors().get("ragflow").contains("secret-ragflow-token"));

            // Reranked by score desc: LightRAG (0.96) > local project doc
            assertEquals("doc-graph-1", result.hits().get(0).documentId());
            // L4 redacted sensitive path and token in both title/uri and content
            assertFalse(result.formattedContext().contains("sk-live-987654321"));
            assertFalse(result.formattedContext().contains("/Users/admin/graph.md"));
            assertTrue(result.formattedContext().contains("[REDACTED]"));
            assertTrue(result.formattedContext().contains("[REDACTED_PATH]"));

            // Layer filter restricts execution to project_document only (no ragflow error)
            KnowledgeContracts.KnowledgeScope localOnlyScope =
                    KnowledgeContracts.KnowledgeScope.of("u1", "p1", null, List.of(), Set.of("project_document"));
            KnowledgeContracts.RetrievalResult localOnlyResult =
                    gateway.retrieve(KnowledgeContracts.KnowledgeQuery.of("gateway", 5, localOnlyScope));
            assertEquals(1, localOnlyResult.hits().size());
            assertTrue(localOnlyResult.providerErrors().isEmpty());

            // Backward-compatible KnowledgeGateway interface
            KnowledgeGateway legacyPort = gateway;
            List<KnowledgeGateway.SearchHit> legacyHits = legacyPort.search("p1", "u1", "gateway", 5);
            assertEquals(2, legacyHits.size());
            assertFalse(legacyHits.get(0).excerpt().contains("sk-live-987654321"));
        }
    }
}
