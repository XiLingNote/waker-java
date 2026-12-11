package com.waker.server.project;

import static org.hamcrest.Matchers.containsString;
import static org.hamcrest.Matchers.greaterThanOrEqualTo;
import static org.hamcrest.Matchers.hasSize;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.delete;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.multipart;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.patch;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.put;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.content;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.header;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.waker.common.limiter.PriorityLlmLimiter;
import com.waker.runtime.config.WakerRuntimeProperties;
import com.waker.runtime.llm.LlmMetricsRecorder;
import com.waker.runtime.llm.PriorityGuardedModel;
import com.waker.runtime.llm.WakerLlmModelFactory;
import com.waker.storage.thread.ThreadMetaRecord;
import com.waker.storage.thread.ThreadMetaRepository;
import io.agentscope.core.message.Msg;
import io.agentscope.core.message.MsgRole;
import io.agentscope.core.message.TextBlock;
import io.agentscope.core.model.ChatResponse;
import io.agentscope.core.model.GenerateOptions;
import io.agentscope.core.model.Model;
import io.agentscope.core.model.ToolSchema;
import io.agentscope.core.state.AgentState;
import io.agentscope.core.state.AgentStateStore;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.util.List;
import org.junit.jupiter.api.Test;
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
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.MvcResult;
import reactor.core.publisher.Flux;

@SpringBootTest(
        webEnvironment = SpringBootTest.WebEnvironment.MOCK,
        properties = {
            "waker.workspace.data-dir=${java.io.tmpdir}/waker-s08-ws-${random.uuid}",
            "waker.runtime.workspace-root=${java.io.tmpdir}/waker-s08-rt-${random.uuid}",
            "waker.runtime.skills.shared-root=${java.io.tmpdir}/waker-s08-skills-${random.uuid}"
        })
@AutoConfigureMockMvc
@ActiveProfiles("test")
@DirtiesContext(classMode = DirtiesContext.ClassMode.AFTER_CLASS)
class WorkspaceRoutesIntegrationTest {

    @TestConfiguration
    static class StubLlmConfig {

        @Bean
        @Primary
        WakerLlmModelFactory stubWakerLlmModelFactory(
                WakerRuntimeProperties properties, PriorityLlmLimiter limiter, LlmMetricsRecorder metricsRecorder) {
            return modelName -> {
                String resolved = (modelName == null || modelName.isBlank()) ? properties.defaultModel() : modelName;
                Model delegate = new Model() {
                    @Override
                    public Flux<ChatResponse> stream(
                            List<Msg> messages, List<ToolSchema> tools, GenerateOptions options) {
                        return Flux.just(ChatResponse.builder()
                                .content(List.of(TextBlock.builder()
                                        .text("Please summarize the Q4 roadmap with milestones.")
                                        .build()))
                                .finishReason("stop")
                                .build());
                    }

                    @Override
                    public String getModelName() {
                        return resolved;
                    }
                };
                return new PriorityGuardedModel(
                        delegate,
                        limiter,
                        properties.llm().acquireTimeoutMillis(),
                        properties.llm().isStripReasoningEffort(),
                        metricsRecorder);
            };
        }
    }

    @Autowired
    private MockMvc mockMvc;

    @Autowired
    private ObjectMapper objectMapper;

    @Autowired
    private ThreadMetaRepository threadMetaRepository;

    @Autowired
    private AgentStateStore agentStateStore;

    @Test
    void fullNoDbWorkspaceLifecycleProjectsDocsTrashUploadsArtifactsSharesFeedbackPolishAndMemory() throws Exception {
        // 1. Initialize admin (alice) and register secondary user (bob) for isolation checks
        MvcResult initRes = mockMvc.perform(post("/api/auth/initialize")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"username\":\"alice\",\"email\":\"alice@local\",\"password\":\"AliceStrong1!\"}"))
                .andExpect(status().isOk())
                .andReturn();
        JsonNode aliceJson = objectMapper.readTree(initRes.getResponse().getContentAsString());
        String aliceId = aliceJson.get("user").get("id").asText();
        String aliceAuth = "Bearer " + aliceJson.get("access_token").asText();

        MvcResult regRes = mockMvc.perform(post("/api/auth/register")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"username\":\"bob\",\"email\":\"bob@local\",\"password\":\"BobStrong1!\"}"))
                .andExpect(status().isOk())
                .andReturn();
        String bobAuth = "Bearer "
                + objectMapper
                        .readTree(regRes.getResponse().getContentAsString())
                        .get("access_token")
                        .asText();

        // 2. Input Polish: blank validation (400) & real mocked WakerLlmModelFactory path
        mockMvc.perform(post("/api/input-polish")
                        .header(HttpHeaders.AUTHORIZATION, aliceAuth)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"text\":\"   \"}"))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.error").value("INVALID_ARGUMENT"));

        mockMvc.perform(post("/api/input-polish")
                        .header(HttpHeaders.AUTHORIZATION, aliceAuth)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"text\":\"summarize q4 roadmap pls\"}"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.changed").value(true))
                .andExpect(jsonPath("$.fallback").value(false))
                .andExpect(jsonPath("$.polished", containsString("Q4 roadmap")));

        // 3. Projects CRUD + archive/restore + config + threads + memory toggle/promote-to-instructions
        mockMvc.perform(get("/api/projects/config").header(HttpHeaders.AUTHORIZATION, aliceAuth))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.instructions_max_bytes").value(16384))
                .andExpect(jsonPath("$.trash_retention_days").value(30));

        MvcResult projRes = mockMvc.perform(
                        post("/api/projects")
                                .header(HttpHeaders.AUTHORIZATION, aliceAuth)
                                .contentType(MediaType.APPLICATION_JSON)
                                .content(
                                        """
                                {
                                  "name": "Waker Launch",
                                  "description": "Q4 Launch workspace",
                                  "instructions": "Respond concisely.",
                                  "presentation": {"color": "blue"}
                                }
                                """))
                .andExpect(status().isCreated())
                .andExpect(jsonPath("$.name").value("Waker Launch"))
                .andExpect(jsonPath("$.status").value("active"))
                .andReturn();
        String projectId = objectMapper
                .readTree(projRes.getResponse().getContentAsString())
                .get("id")
                .asText();

        // Cross-user isolation on project
        mockMvc.perform(get("/api/projects/" + projectId).header(HttpHeaders.AUTHORIZATION, bobAuth))
                .andExpect(status().isNotFound());

        mockMvc.perform(patch("/api/projects/" + projectId)
                        .header(HttpHeaders.AUTHORIZATION, aliceAuth)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"name\":\"Waker Launch v2\"}"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.name").value("Waker Launch v2"));

        mockMvc.perform(post("/api/projects/" + projectId + "/archive").header(HttpHeaders.AUTHORIZATION, aliceAuth))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.status").value("archived"));

        mockMvc.perform(get("/api/projects").param("status", "archived").header(HttpHeaders.AUTHORIZATION, aliceAuth))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.projects", hasSize(1)));

        mockMvc.perform(post("/api/projects/" + projectId + "/restore").header(HttpHeaders.AUTHORIZATION, aliceAuth))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.status").value("active"));

        // 4. Memory routes (Global + Project + Promote to Global + Promote to Project Instructions)
        MvcResult globalMemRes = mockMvc.perform(post("/api/memory")
                        .header(HttpHeaders.AUTHORIZATION, aliceAuth)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(
                                "{\"agent_name\":\"general-assistant\",\"fact_text\":\"User prefers bullet points.\"}"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.scope").value("global"))
                .andReturn();
        String globalMemId = objectMapper
                .readTree(globalMemRes.getResponse().getContentAsString())
                .get("id")
                .asText();

        mockMvc.perform(get("/api/memory")
                        .param("agent_name", "general-assistant")
                        .header(HttpHeaders.AUTHORIZATION, aliceAuth))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.items", hasSize(1)));

        mockMvc.perform(get("/api/memory/markdown")
                        .param("agent_name", "general-assistant")
                        .header(HttpHeaders.AUTHORIZATION, aliceAuth))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.markdown", containsString("User prefers bullet points.")));

        MvcResult projMemRes = mockMvc.perform(post("/api/projects/" + projectId + "/memory")
                        .header(HttpHeaders.AUTHORIZATION, aliceAuth)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"fact_text\":\"Deploy target is ARM64 Docker.\"}"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.scope").value("project"))
                .andReturn();
        String projMemId = objectMapper
                .readTree(projMemRes.getResponse().getContentAsString())
                .get("id")
                .asText();

        // Promote project memory fact -> global memory
        mockMvc.perform(post("/api/projects/" + projectId + "/memory/" + projMemId + "/promote")
                        .header(HttpHeaders.AUTHORIZATION, aliceAuth)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"agent_name\":\"ops-oncall\"}"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.scope").value("global"));

        // Promote another project memory fact -> project instructions (with optimistic lock conflict test)
        MvcResult projMem2Res = mockMvc.perform(post("/api/projects/" + projectId + "/memory")
                        .header(HttpHeaders.AUTHORIZATION, aliceAuth)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"fact_text\":\"Always verify Spotless formatting.\"}"))
                .andExpect(status().isOk())
                .andReturn();
        String projMem2Id = objectMapper
                .readTree(projMem2Res.getResponse().getContentAsString())
                .get("id")
                .asText();

        mockMvc.perform(post("/api/projects/" + projectId + "/memory/" + projMem2Id + "/promote-to-instructions")
                        .header(HttpHeaders.AUTHORIZATION, aliceAuth)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"expected_instructions\":\"stale-value\"}"))
                .andExpect(status().isConflict());

        mockMvc.perform(post("/api/projects/" + projectId + "/memory/" + projMem2Id + "/promote-to-instructions")
                        .header(HttpHeaders.AUTHORIZATION, aliceAuth)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"expected_instructions\":\"Respond concisely.\"}"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.instructions", containsString("Always verify Spotless formatting.")));

        mockMvc.perform(delete("/api/memory/" + globalMemId).header(HttpHeaders.AUTHORIZATION, aliceAuth))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.status").value("deleted"));

        // Toggle project memory off then back on
        mockMvc.perform(patch("/api/projects/" + projectId + "/memory")
                        .header(HttpHeaders.AUTHORIZATION, aliceAuth)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"enabled\":false}"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.enabled").value(false));

        // 5. Project Documents upload + SHA-256 deduplication + CSP headers + Trash restore/purge
        MockMultipartFile docFile = new MockMultipartFile(
                "file",
                "architecture.html",
                "text/html",
                "<html><body><h1>Architecture</h1><script>alert(1)</script></body></html>"
                        .getBytes(StandardCharsets.UTF_8));
        MvcResult docRes = mockMvc.perform(multipart("/api/projects/" + projectId + "/documents")
                        .file(docFile)
                        .header(HttpHeaders.AUTHORIZATION, aliceAuth))
                .andExpect(status().isCreated())
                .andExpect(jsonPath("$.deduplicated").value(false))
                .andReturn();
        String docId = objectMapper
                .readTree(docRes.getResponse().getContentAsString())
                .get("document")
                .get("id")
                .asText();

        // Duplicate upload -> 200 OK & deduplicated=true
        mockMvc.perform(multipart("/api/projects/" + projectId + "/documents")
                        .file(docFile)
                        .header(HttpHeaders.AUTHORIZATION, aliceAuth))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.deduplicated").value(true));

        // Active content (text/html) forces attachment + Sandbox CSP + nosniff
        mockMvc.perform(get("/api/projects/" + projectId + "/documents/" + docId + "/content")
                        .header(HttpHeaders.AUTHORIZATION, aliceAuth))
                .andExpect(status().isOk())
                .andExpect(header().string("X-Content-Type-Options", "nosniff"))
                .andExpect(header().string("Content-Security-Policy", containsString("sandbox")))
                .andExpect(header().string(HttpHeaders.CONTENT_DISPOSITION, containsString("attachment")));

        // Markdown format
        mockMvc.perform(get("/api/projects/" + projectId + "/documents/" + docId + "/content")
                        .param("format", "markdown")
                        .header(HttpHeaders.AUTHORIZATION, aliceAuth))
                .andExpect(status().isOk())
                .andExpect(content().string(containsString("Architecture")));

        // Soft delete -> Trash -> Restore -> Soft delete -> Purge
        mockMvc.perform(delete("/api/projects/" + projectId + "/documents/" + docId)
                        .header(HttpHeaders.AUTHORIZATION, aliceAuth))
                .andExpect(status().isNoContent());

        mockMvc.perform(get("/api/trash/documents").header(HttpHeaders.AUTHORIZATION, aliceAuth))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.total").value(1));

        mockMvc.perform(post("/api/trash/documents/" + docId + "/restore")
                        .header(HttpHeaders.AUTHORIZATION, aliceAuth)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{}"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.outcome").value("restored"));

        mockMvc.perform(delete("/api/projects/" + projectId + "/documents/" + docId)
                        .header(HttpHeaders.AUTHORIZATION, aliceAuth))
                .andExpect(status().isNoContent());

        mockMvc.perform(post("/api/trash/purge").header(HttpHeaders.AUTHORIZATION, aliceAuth))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.purged").value(1));

        // 6. Thread Uploads + Artifacts + Path Traversal Defense + Document attach/promote
        String threadId = "thread-ws-001";
        Instant now = Instant.now();
        threadMetaRepository.create(new ThreadMetaRecord(
                threadId,
                aliceId,
                projectId,
                "Workspace Test Thread",
                "general-assistant",
                "idle",
                2L,
                "{}",
                "{}",
                null,
                now,
                now));

        mockMvc.perform(get("/api/projects/" + projectId + "/threads").header(HttpHeaders.AUTHORIZATION, aliceAuth))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$", hasSize(1)))
                .andExpect(jsonPath("$[0].thread_id").value(threadId));

        mockMvc.perform(get("/api/threads/" + threadId + "/uploads/limits")
                        .header(HttpHeaders.AUTHORIZATION, aliceAuth))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.max_files").value(10));

        MockMultipartFile uploadTxt = new MockMultipartFile(
                "files", "brief.txt", "text/plain", "Project launch checklist".getBytes(StandardCharsets.UTF_8));
        mockMvc.perform(multipart("/api/threads/" + threadId + "/uploads")
                        .file(uploadTxt)
                        .header(HttpHeaders.AUTHORIZATION, aliceAuth))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.success").value(true))
                .andExpect(jsonPath("$.files[0].markdown_file").value("brief.txt.md"));

        // Promote thread upload to project shelf
        mockMvc.perform(post("/api/projects/" + projectId + "/documents/from-thread")
                        .header(HttpHeaders.AUTHORIZATION, aliceAuth)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"thread_id\":\"" + threadId + "\",\"kind\":\"upload\",\"path\":\"brief.txt\"}"))
                .andExpect(status().isCreated())
                .andExpect(jsonPath("$.document.source_thread_id").value(threadId));

        // Cross-user isolation on thread uploads
        mockMvc.perform(get("/api/threads/" + threadId + "/uploads/list").header(HttpHeaders.AUTHORIZATION, bobAuth))
                .andExpect(status().isNotFound());

        // Artifacts write + optimistic lock (expected_sha256) + read (ETag & CSP) + ZIP + traversal block
        MvcResult artPutRes = mockMvc.perform(put("/api/threads/" + threadId + "/artifacts/summary.md")
                        .header(HttpHeaders.AUTHORIZATION, aliceAuth)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"content\":\"# Launch Summary\\nReady.\"}"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.path").value("summary.md"))
                .andReturn();
        String initialSha = objectMapper
                .readTree(artPutRes.getResponse().getContentAsString())
                .get("sha256")
                .asText();

        mockMvc.perform(put("/api/threads/" + threadId + "/artifacts/summary.md")
                        .header(HttpHeaders.AUTHORIZATION, aliceAuth)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"content\":\"stale write\",\"expected_sha256\":\"0000\"}"))
                .andExpect(status().isConflict());

        mockMvc.perform(put("/api/threads/" + threadId + "/artifacts/summary.md")
                        .header(HttpHeaders.AUTHORIZATION, aliceAuth)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"content\":\"# Launch Summary\\nUpdated.\",\"expected_sha256\":\"" + initialSha
                                + "\"}"))
                .andExpect(status().isOk());

        mockMvc.perform(get("/api/threads/" + threadId + "/artifacts/summary.md")
                        .header(HttpHeaders.AUTHORIZATION, aliceAuth))
                .andExpect(status().isOk())
                .andExpect(header().exists("ETag"))
                .andExpect(header().string("Content-Security-Policy", containsString("sandbox")))
                .andExpect(content().string(containsString("Updated.")));

        mockMvc.perform(get("/api/threads/" + threadId + "/artifacts/archive")
                        .header(HttpHeaders.AUTHORIZATION, aliceAuth))
                .andExpect(status().isOk())
                .andExpect(header().string(HttpHeaders.CONTENT_TYPE, containsString("application/zip")));

        // Encoded traversal attempt must be rejected with 400 PATH_TRAVERSAL_DENIED
        mockMvc.perform(get(URI.create("/api/threads/" + threadId + "/artifacts/%2e%2e/%2e%2e/etc/passwd"))
                        .header(HttpHeaders.AUTHORIZATION, aliceAuth))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.error").value("PATH_TRAVERSAL_DENIED"));

        mockMvc.perform(put(URI.create("/api/threads/" + threadId + "/artifacts/%2e%2e/escape.txt"))
                        .header(HttpHeaders.AUTHORIZATION, aliceAuth)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"content\":\"pwned\"}"))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.error").value("PATH_TRAVERSAL_DENIED"));

        // Delete uploaded file
        mockMvc.perform(delete("/api/threads/" + threadId + "/uploads/brief.txt")
                        .header(HttpHeaders.AUTHORIZATION, aliceAuth))
                .andExpect(status().isOk());

        // 7. Thread Shares: populate AgentStateStore -> create -> public read -> fork -> revoke
        AgentState threadState = AgentState.builder()
                .sessionId(threadId)
                .userId(aliceId)
                .context(List.of(
                        Msg.builder()
                                .role(MsgRole.USER)
                                .textContent("Status check?")
                                .build(),
                        Msg.builder()
                                .role(MsgRole.ASSISTANT)
                                .textContent("All systems nominal.")
                                .build()))
                .build();
        agentStateStore.save(aliceId, threadId, "agent_state", threadState);

        MvcResult shareRes = mockMvc.perform(post("/api/threads/" + threadId + "/shares")
                        .header(HttpHeaders.AUTHORIZATION, aliceAuth)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"expires_in_seconds\":3600}"))
                .andExpect(status().isCreated())
                .andExpect(header().string("Cache-Control", "no-store"))
                .andReturn();
        JsonNode shareJson = objectMapper.readTree(shareRes.getResponse().getContentAsString());
        String shareId = shareJson.get("id").asText();
        String shareToken = shareJson.get("share_token").asText();

        // Public read without auth
        mockMvc.perform(get("/api/shares/" + shareToken))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.title").value("Workspace Test Thread"))
                .andExpect(jsonPath("$.messages", hasSize(2)))
                .andExpect(jsonPath("$.messages[1].content").value("All systems nominal."))
                .andExpect(jsonPath("$.artifacts", hasSize(greaterThanOrEqualTo(1))));

        // Public artifact read via shareToken
        mockMvc.perform(get("/api/shares/" + shareToken + "/artifacts/outputs/summary.md"))
                .andExpect(status().isOk())
                .andExpect(content().string(containsString("Updated.")));

        // Authenticated fork by bob restores conversation into bob's AgentStateStore
        MvcResult forkRes = mockMvc.perform(
                        post("/api/shares/" + shareToken + "/fork").header(HttpHeaders.AUTHORIZATION, bobAuth))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.thread_id").isNotEmpty())
                .andReturn();
        String forkedThreadId = objectMapper
                .readTree(forkRes.getResponse().getContentAsString())
                .get("thread_id")
                .asText();
        String bobId = objectMapper
                .readTree(regRes.getResponse().getContentAsString())
                .get("user")
                .get("id")
                .asText();
        assertTrue(agentStateStore
                .get(bobId, forkedThreadId, "agent_state", AgentState.class)
                .isPresent());
        assertEquals(
                2,
                agentStateStore
                        .get(bobId, forkedThreadId, "agent_state", AgentState.class)
                        .orElseThrow()
                        .getContext()
                        .size());

        // Revoke share -> subsequent read returns 404
        mockMvc.perform(delete("/api/threads/" + threadId + "/shares/" + shareId)
                        .header(HttpHeaders.AUTHORIZATION, aliceAuth))
                .andExpect(status().isNoContent());
        mockMvc.perform(get("/api/shares/" + shareToken)).andExpect(status().isNotFound());

        // 8. Feedback CRUD + Stats + Validation
        String runId = "run-ws-001";
        mockMvc.perform(put("/api/threads/" + threadId + "/runs/" + runId + "/feedback")
                        .header(HttpHeaders.AUTHORIZATION, aliceAuth)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"rating\":5,\"comment\":\"invalid rating\"}"))
                .andExpect(status().isBadRequest());

        mockMvc.perform(put("/api/threads/" + threadId + "/runs/" + runId + "/feedback")
                        .header(HttpHeaders.AUTHORIZATION, aliceAuth)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"rating\":1,\"comment\":\"Great summary\"}"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.rating").value(1));

        // Duplicate POST create returns 409
        mockMvc.perform(post("/api/threads/" + threadId + "/runs/" + runId + "/feedback")
                        .header(HttpHeaders.AUTHORIZATION, aliceAuth)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"rating\":1,\"comment\":\"Duplicate\"}"))
                .andExpect(status().isConflict());

        mockMvc.perform(get("/api/threads/" + threadId + "/runs/" + runId + "/feedback/stats")
                        .header(HttpHeaders.AUTHORIZATION, aliceAuth))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.total").value(1))
                .andExpect(jsonPath("$.positive").value(1))
                .andExpect(jsonPath("$.negative").value(0));

        mockMvc.perform(delete("/api/threads/" + threadId + "/runs/" + runId + "/feedback")
                        .header(HttpHeaders.AUTHORIZATION, aliceAuth))
                .andExpect(status().isNoContent());

        assertFalse(mockMvc.perform(get("/api/threads/" + threadId + "/runs/" + runId + "/feedback")
                        .header(HttpHeaders.AUTHORIZATION, aliceAuth))
                .andExpect(status().isOk())
                .andReturn()
                .getResponse()
                .getContentAsString()
                .contains("Great summary"));
    }
}
