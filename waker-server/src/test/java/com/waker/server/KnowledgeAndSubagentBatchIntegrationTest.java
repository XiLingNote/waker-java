package com.waker.server;

import static org.hamcrest.Matchers.containsString;
import static org.hamcrest.Matchers.hasItem;
import static org.hamcrest.Matchers.not;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.asyncDispatch;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.multipart;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.content;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.header;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.request;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.waker.common.limiter.PriorityLlmLimiter;
import com.waker.runtime.config.WakerRuntimeProperties;
import com.waker.runtime.llm.LlmMetricsRecorder;
import com.waker.runtime.llm.PriorityGuardedModel;
import com.waker.runtime.llm.WakerLlmModelFactory;
import io.agentscope.core.message.Msg;
import io.agentscope.core.message.MsgRole;
import io.agentscope.core.message.TextBlock;
import io.agentscope.core.message.ToolResultBlock;
import io.agentscope.core.message.ToolUseBlock;
import io.agentscope.core.model.ChatResponse;
import io.agentscope.core.model.GenerateOptions;
import io.agentscope.core.model.Model;
import io.agentscope.core.model.ToolSchema;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Primary;
import org.springframework.http.HttpHeaders;
import org.springframework.http.MediaType;
import org.springframework.mock.web.MockMultipartFile;
import org.springframework.test.annotation.DirtiesContext;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.MvcResult;
import reactor.core.publisher.Flux;

/**
 * End-to-end integration tests for Wave B5 backend capabilities:
 * <ol>
 *   <li>{@code GET /api/knowledge/catalog} with per-user isolation and provider status;</li>
 *   <li>AG-UI {@code forwardedProps.knowledgeScope} propagation into {@code WakerSessionContextHook} and
 *       {@code WakerKnowledgeTools} ({@code disabled} and {@code selected});</li>
 *   <li>{@code /api/threads/{threadId}/subagent-batches} full lifecycle (virtual-thread execution, retry, cancel, JSONL export).</li>
 * </ol>
 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.MOCK)
@AutoConfigureMockMvc
@ActiveProfiles("test")
@DirtiesContext(classMode = DirtiesContext.ClassMode.AFTER_CLASS)
class KnowledgeAndSubagentBatchIntegrationTest {

    @TempDir
    static Path tempDir;

    private static final AtomicInteger FLAKY_SUBAGENT_ATTEMPTS = new AtomicInteger(0);

    @DynamicPropertySource
    static void registerProps(DynamicPropertyRegistry registry) {
        registry.add("waker.workspace.data-dir", () -> tempDir.resolve("workspace-data")
                .toString());
        registry.add("waker.runtime.workspace-root", () -> tempDir.resolve("runtime-ws")
                .toString());
    }

    @Autowired
    private MockMvc mockMvc;

    @Autowired
    private ObjectMapper objectMapper;

    @Test
    void verifiesKnowledgeCatalogScopePropagationAndSubagentBatchLifecycle() throws Exception {
        // 1. Initialize primary user and secondary user
        MvcResult init = mockMvc.perform(post("/api/auth/initialize")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"username\":\"wave5_owner\",\"password\":\"Wave5Pass123!\"}"))
                .andExpect(status().isOk())
                .andReturn();
        String ownerAuth = "Bearer "
                + objectMapper
                        .readTree(init.getResponse().getContentAsString())
                        .get("access_token")
                        .asText();

        MvcResult regOther = mockMvc.perform(post("/api/auth/register")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"username\":\"wave5_other\",\"password\":\"OtherPass123!\"}"))
                .andExpect(status().isOk())
                .andReturn();
        String otherAuth = "Bearer "
                + objectMapper
                        .readTree(regOther.getResponse().getContentAsString())
                        .get("access_token")
                        .asText();

        // 2. Create two projects for owner and one private project for other user
        String projAId = createProject(ownerAuth, "Alpha Research", "Alpha docs");
        String projBId = createProject(ownerAuth, "Beta Research", "Beta docs");
        String otherProjId = createProject(otherAuth, "Secret Foreign Project", "Must not leak");

        uploadProjectDoc(ownerAuth, projAId, "alpha-latency-spec.md", "Alpha latency budget target is 42ms.");
        uploadProjectDoc(ownerAuth, projBId, "beta-latency-spec.md", "Beta latency budget target is 88ms.");
        uploadProjectDoc(otherAuth, otherProjId, "foreign-spec.md", "Foreign secret latency 7ms.");

        // 3. GET /api/knowledge/catalog returns only owner's projects/docs and provider statuses
        mockMvc.perform(get("/api/knowledge/catalog").header(HttpHeaders.AUTHORIZATION, ownerAuth))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.total_projects").value(2))
                .andExpect(jsonPath("$.total_documents").value(2))
                .andExpect(jsonPath("$.projects[*].name", hasItem("Alpha Research")))
                .andExpect(jsonPath("$.projects[*].name", hasItem("Beta Research")))
                .andExpect(jsonPath("$.projects[*].name", not(hasItem("Secret Foreign Project"))))
                .andExpect(jsonPath("$.providers[*].name", hasItem("project_document")))
                .andExpect(jsonPath("$.providers[*].name", hasItem("ragflow")))
                .andExpect(jsonPath("$.providers[*].name", hasItem("lightrag")));

        // 4. Create an employee with knowledge tool enabled
        String empId = "kb-scope-researcher";
        mockMvc.perform(
                        post("/api/employees")
                                .header(HttpHeaders.AUTHORIZATION, ownerAuth)
                                .contentType(MediaType.APPLICATION_JSON)
                                .content(
                                        """
                                {
                                  "id": "kb-scope-researcher",
                                  "name": "KB Scope Researcher",
                                  "role": "Researcher",
                                  "system_prompt": "Use knowledge_search when allowed.",
                                  "allowed_tools": ["knowledge"],
                                  "max_steps": 6,
                                  "enabled": true
                                }
                                """))
                .andExpect(status().isCreated());

        // 5a. AG-UI with forwardedProps.knowledgeScope.mode=disabled injects disabled guardrail & blocks
        // knowledge_search
        String disabledBody =
                """
                {
                  "threadId": "thr-scope-disabled",
                  "runId": "run-scope-disabled",
                  "forwardedProps": {
                    "projectId": "%s",
                    "knowledgeScope": {
                      "mode": "disabled",
                      "datasetIds": [],
                      "projectIds": []
                    }
                  },
                  "messages": [
                    {"id": "m-d1", "role": "user", "content": "PROBE_KB_SCOPE"}
                  ]
                }
                """
                        .formatted(projAId);
        String disabledSse = executeAguiSsePost("/agui/run/" + empId, ownerAuth, disabledBody);
        assertTrue(disabledSse.contains("SCOPE_SYS_DISABLED"), "Expected disabled prompt guardrail: " + disabledSse);
        assertTrue(
                disabledSse.contains("KB_RESULT:Knowledge retrieval is disabled"),
                "Expected WakerKnowledgeTools to block search: " + disabledSse);

        // 5b. AG-UI with forwardedProps.knowledgeScope.mode=selected filters out non-owned project and restricts hits
        String selectedBody =
                """
                {
                  "threadId": "thr-scope-selected",
                  "runId": "run-scope-selected",
                  "forwardedProps": {
                    "knowledgeScope": {
                      "mode": "selected",
                      "datasetIds": [],
                      "projectIds": ["%s", "%s"]
                    }
                  },
                  "messages": [
                    {"id": "m-s1", "role": "user", "content": "PROBE_KB_SCOPE"}
                  ]
                }
                """
                        .formatted(projAId, otherProjId);
        String selectedSse = executeAguiSsePost("/agui/run/" + empId, ownerAuth, selectedBody);
        assertTrue(selectedSse.contains("SCOPE_SYS_SELECTED"), "Expected selected prompt constraint: " + selectedSse);
        assertTrue(selectedSse.contains("alpha-latency-spec.md"), "Expected Alpha doc hit: " + selectedSse);
        assertTrue(
                !selectedSse.contains("beta-latency-spec.md"), "Unselected Beta doc must not appear: " + selectedSse);
        assertTrue(!selectedSse.contains("foreign-spec.md"), "Non-owned project doc must not appear: " + selectedSse);

        // 6. Subagent Batch full lifecycle via REST endpoints
        String batchThreadId = "thr-batch-e2e";
        FLAKY_SUBAGENT_ATTEMPTS.set(0);
        MvcResult createBatchRes = mockMvc.perform(
                        post("/api/threads/" + batchThreadId + "/subagent-batches")
                                .header(HttpHeaders.AUTHORIZATION, ownerAuth)
                                .contentType(MediaType.APPLICATION_JSON)
                                .content(
                                        """
                                {
                                  "title": "Q4 Multi-Angle Research",
                                  "max_concurrency": 2,
                                  "items": [
                                    {"item_key": "market", "role_name": "general-assistant", "prompt": "BATCH_TASK_OK market"},
                                    {"item_key": "tech", "role_name": "general-assistant", "prompt": "BATCH_TASK_FLAKY tech"},
                                    {"item_key": "synthesis", "role_name": "general-assistant", "prompt": "BATCH_TASK_OK synthesis", "depends_on": ["market", "tech"]}
                                  ]
                                }
                                """))
                .andExpect(status().isCreated())
                .andExpect(jsonPath("$.title").value("Q4 Multi-Angle Research"))
                .andExpect(jsonPath("$.total_items").value(3))
                .andReturn();
        String batchId = objectMapper
                .readTree(createBatchRes.getResponse().getContentAsString())
                .get("id")
                .asText();

        // Wait until first pass reaches partial_failed (tech failed once, synthesis cascaded)
        JsonNode partialDetail = awaitBatchStatus(ownerAuth, batchThreadId, batchId, "partial_failed");
        assertEquals(1, partialDetail.get("completed_items").asInt());
        assertEquals(2, partialDetail.get("failed_items").asInt());

        String failedTechId = null;
        for (JsonNode item : partialDetail.get("items")) {
            if ("tech".equals(item.get("item_key").asText())) {
                failedTechId = item.get("id").asText();
            }
        }
        assertTrue(failedTechId != null && !failedTechId.isBlank());

        // Retry failed item 'tech' -> both 'tech' and downstream 'synthesis' succeed
        mockMvc.perform(post("/api/threads/" + batchThreadId + "/subagent-batches/" + batchId + "/items/" + failedTechId
                                + "/retry")
                        .header(HttpHeaders.AUTHORIZATION, ownerAuth))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.status").value("running"));

        JsonNode completedDetail = awaitBatchStatus(ownerAuth, batchThreadId, batchId, "completed");
        assertEquals(3, completedDetail.get("completed_items").asInt());
        assertEquals(0, completedDetail.get("failed_items").asInt());

        // List batches for thread
        mockMvc.perform(get("/api/threads/" + batchThreadId + "/subagent-batches")
                        .header(HttpHeaders.AUTHORIZATION, ownerAuth))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.total").value(1))
                .andExpect(jsonPath("$.batches[0].id").value(batchId))
                .andExpect(jsonPath("$.batches[0].status").value("completed"));

        // Export JSONL
        MvcResult exportRes = mockMvc.perform(
                        get("/api/threads/" + batchThreadId + "/subagent-batches/" + batchId + "/export")
                                .header(HttpHeaders.AUTHORIZATION, ownerAuth))
                .andExpect(status().isOk())
                .andExpect(header().string(HttpHeaders.CONTENT_DISPOSITION, containsString(".jsonl")))
                .andReturn();
        String jsonl = exportRes.getResponse().getContentAsString(StandardCharsets.UTF_8);
        String[] lines = jsonl.strip().split("\n");
        assertEquals(3, lines.length);
        assertEquals("market", objectMapper.readTree(lines[0]).get("item_key").asText());
        assertEquals("completed", objectMapper.readTree(lines[2]).get("status").asText());

        // Cross-user access to owner's batch must return 404
        mockMvc.perform(get("/api/threads/" + batchThreadId + "/subagent-batches/" + batchId)
                        .header(HttpHeaders.AUTHORIZATION, otherAuth))
                .andExpect(status().isNotFound());
    }

    private String createProject(String auth, String name, String description) throws Exception {
        MvcResult res = mockMvc.perform(post("/api/projects")
                        .header(HttpHeaders.AUTHORIZATION, auth)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(objectMapper.writeValueAsString(
                                Map.of("name", name, "description", description, "instructions", ""))))
                .andExpect(status().isCreated())
                .andReturn();
        return objectMapper
                .readTree(res.getResponse().getContentAsString())
                .get("id")
                .asText();
    }

    private void uploadProjectDoc(String auth, String projectId, String filename, String text) throws Exception {
        MockMultipartFile file = new MockMultipartFile(
                "file", filename, MediaType.TEXT_MARKDOWN_VALUE, text.getBytes(StandardCharsets.UTF_8));
        mockMvc.perform(multipart("/api/projects/" + projectId + "/documents")
                        .file(file)
                        .header(HttpHeaders.AUTHORIZATION, auth))
                .andExpect(status().isCreated());
    }

    private JsonNode awaitBatchStatus(String auth, String threadId, String batchId, String expectedStatus)
            throws Exception {
        Instant deadline = Instant.now().plus(Duration.ofSeconds(8));
        JsonNode latest = null;
        while (Instant.now().isBefore(deadline)) {
            MvcResult res = mockMvc.perform(get("/api/threads/" + threadId + "/subagent-batches/" + batchId)
                            .header(HttpHeaders.AUTHORIZATION, auth))
                    .andExpect(status().isOk())
                    .andReturn();
            latest = objectMapper.readTree(res.getResponse().getContentAsString());
            if (expectedStatus.equals(latest.get("status").asText())) {
                return latest;
            }
            Thread.sleep(40);
        }
        assertEquals(
                expectedStatus, latest == null ? null : latest.get("status").asText());
        return latest;
    }

    private String executeAguiSsePost(String path, String authHeader, String jsonBody) throws Exception {
        MvcResult mvcResult = mockMvc.perform(post(path)
                        .header(HttpHeaders.AUTHORIZATION, authHeader)
                        .contentType(MediaType.APPLICATION_JSON)
                        .accept(MediaType.TEXT_EVENT_STREAM)
                        .content(jsonBody))
                .andExpect(request().asyncStarted())
                .andReturn();
        mvcResult.getAsyncResult(15_000L);
        MvcResult dispatched = mockMvc.perform(asyncDispatch(mvcResult))
                .andExpect(status().isOk())
                .andExpect(content().contentTypeCompatibleWith(MediaType.TEXT_EVENT_STREAM))
                .andReturn();
        return dispatched.getResponse().getContentAsString();
    }

    @TestConfiguration
    static class StubWave5LlmConfiguration {

        @Bean
        @Primary
        WakerLlmModelFactory stubWave5LlmModelFactory(
                PriorityLlmLimiter limiter, WakerRuntimeProperties runtimeProperties) {
            return modelName -> {
                String resolved =
                        (modelName == null || modelName.isBlank()) ? runtimeProperties.defaultModel() : modelName;
                Model delegate = new Model() {
                    @Override
                    public Flux<ChatResponse> stream(
                            List<Msg> messages, List<ToolSchema> tools, GenerateOptions options) {
                        String sys = messages.stream()
                                .filter(m -> m.getRole() == MsgRole.SYSTEM)
                                .map(Msg::getTextContent)
                                .reduce("", (a, b) -> a + "\n" + b);
                        String userText = messages.stream()
                                .filter(m -> m.getRole() == MsgRole.USER)
                                .map(Msg::getTextContent)
                                .reduce("", (a, b) -> a + "\n" + b);
                        String toolResult = messages.stream()
                                .flatMap(m -> m.getContent().stream())
                                .filter(ToolResultBlock.class::isInstance)
                                .map(b -> ((ToolResultBlock) b)
                                        .getOutput().stream()
                                                .filter(TextBlock.class::isInstance)
                                                .map(tb -> ((TextBlock) tb).getText())
                                                .reduce("", (x, y) -> x + y))
                                .reduce("", (a, b) -> a + "\n" + b);

                        if (userText.contains("BATCH_TASK_FLAKY")) {
                            if (FLAKY_SUBAGENT_ATTEMPTS.incrementAndGet() == 1) {
                                return Flux.error(new RuntimeException("Simulated subagent first-run error"));
                            }
                            return Flux.just(ChatResponse.builder()
                                    .content(List.of(TextBlock.builder()
                                            .text("## Tech Report\nRecovered on retry")
                                            .build()))
                                    .finishReason("stop")
                                    .build());
                        }

                        if (userText.contains("BATCH_TASK_OK")) {
                            return Flux.just(ChatResponse.builder()
                                    .content(List.of(TextBlock.builder()
                                            .text("## Subagent Report\nCompleted: " + userText.trim())
                                            .build()))
                                    .finishReason("stop")
                                    .build());
                        }

                        if (userText.contains("PROBE_KB_SCOPE") && toolResult.isBlank()) {
                            return Flux.just(ChatResponse.builder()
                                    .content(List.of(ToolUseBlock.builder()
                                            .id("tc-kb-1")
                                            .name("knowledge_search")
                                            .input(Map.of("query", "latency", "topK", 5))
                                            .build()))
                                    .finishReason("tool_calls")
                                    .build());
                        }

                        StringBuilder reply = new StringBuilder();
                        if (sys.contains("<knowledge_scope mode=\"disabled\">")) {
                            reply.append("SCOPE_SYS_DISABLED|");
                        }
                        if (sys.contains("<knowledge_scope mode=\"selected\">")) {
                            reply.append("SCOPE_SYS_SELECTED|");
                        }
                        reply.append("KB_RESULT:").append(toolResult.trim());
                        return Flux.just(ChatResponse.builder()
                                .content(List.of(TextBlock.builder()
                                        .text(reply.toString())
                                        .build()))
                                .finishReason("stop")
                                .build());
                    }

                    @Override
                    public String getModelName() {
                        return resolved;
                    }
                };
                return new PriorityGuardedModel(delegate, limiter, 5000L, true, LlmMetricsRecorder.noop(limiter));
            };
        }
    }
}
