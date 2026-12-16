package com.waker.server.usage;

import static org.hamcrest.Matchers.containsString;
import static org.hamcrest.Matchers.greaterThan;
import static org.hamcrest.Matchers.hasSize;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.asyncDispatch;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.put;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.request;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.waker.common.limiter.PriorityLlmLimiter;
import com.waker.runtime.agent.RunRecorder;
import com.waker.runtime.config.WakerRuntimeProperties;
import com.waker.runtime.llm.LlmMetricsRecorder;
import com.waker.runtime.llm.PriorityGuardedModel;
import com.waker.runtime.llm.WakerLlmModelFactory;
import com.waker.server.workspace.WorkspaceFileStore;
import com.waker.storage.run.RunRecord;
import com.waker.storage.run.RunRepository;
import com.waker.storage.run.RunTokenUsage;
import io.agentscope.core.message.Msg;
import io.agentscope.core.message.TextBlock;
import io.agentscope.core.model.ChatResponse;
import io.agentscope.core.model.ChatUsage;
import io.agentscope.core.model.GenerateOptions;
import io.agentscope.core.model.Model;
import io.agentscope.core.model.ToolSchema;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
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
import org.springframework.test.annotation.DirtiesContext;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.MvcResult;
import reactor.core.publisher.Flux;

@SpringBootTest(
        webEnvironment = SpringBootTest.WebEnvironment.MOCK,
        properties = {
            "waker.workspace.data-dir=${java.io.tmpdir}/waker-usage-ws-${random.uuid}",
            "waker.runtime.workspace-root=${java.io.tmpdir}/waker-usage-rt-${random.uuid}",
            "waker.runtime.skills.shared-root=${java.io.tmpdir}/waker-usage-skills-${random.uuid}"
        })
@AutoConfigureMockMvc
@ActiveProfiles("test")
@DirtiesContext(classMode = DirtiesContext.ClassMode.AFTER_CLASS)
class ConsoleUsageIntegrationTest {

    @Autowired
    private MockMvc mockMvc;

    @Autowired
    private ObjectMapper objectMapper;

    @Autowired
    private RunRepository runRepository;

    @Autowired
    private RunRecorder runRecorder;

    @Autowired
    private WorkspaceFileStore workspaceFileStore;

    @Test
    void recordsAguiRunsAndServesUsageDashboardRunsHistoryThreadUsageAndWorkspaceChanges() throws Exception {
        // Unauthenticated requests are rejected
        mockMvc.perform(get("/api/console/usage")).andExpect(status().isUnauthorized());
        mockMvc.perform(get("/api/console/runs")).andExpect(status().isUnauthorized());

        // Initialize alice and register bob
        MvcResult aliceRes = mockMvc.perform(post("/api/auth/initialize")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"username\":\"usage_alice\",\"email\":\"ua@local\",\"password\":\"StrongPass1!\"}"))
                .andExpect(status().isOk())
                .andReturn();
        JsonNode aliceNode = objectMapper.readTree(aliceRes.getResponse().getContentAsString());
        String aliceToken = aliceNode.get("access_token").asText();
        String aliceUserId = aliceNode.get("user").get("id").asText();

        MvcResult bobRes = mockMvc.perform(post("/api/auth/register")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"username\":\"usage_bob\",\"email\":\"ub@local\",\"password\":\"StrongPass1!\"}"))
                .andExpect(status().isOk())
                .andReturn();
        String bobToken = objectMapper
                .readTree(bobRes.getResponse().getContentAsString())
                .get("access_token")
                .asText();

        // Create thread metadata for alice
        mockMvc.perform(put("/api/threads/thr-usage-1")
                        .header(HttpHeaders.AUTHORIZATION, "Bearer " + aliceToken)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"title\":\"Quarterly Research\"}"))
                .andExpect(status().isOk());

        // 1. Trigger a real AG-UI SSE run and verify automatic run persistence with token usage
        String aguiBody =
                """
                {
                  "threadId": "thr-usage-1",
                  "runId": "run-agui-live-1",
                  "messages": [{"id": "m1", "role": "user", "content": "Analyze Q4 adoption metrics"}],
                  "forwardedProps": {"modelName": "gemini-3.5-flash-lite"}
                }
                """;
        MvcResult started = mockMvc.perform(post("/agui/run/general-assistant")
                        .header(HttpHeaders.AUTHORIZATION, "Bearer " + aliceToken)
                        .contentType(MediaType.APPLICATION_JSON)
                        .accept(MediaType.TEXT_EVENT_STREAM)
                        .content(aguiBody))
                .andExpect(request().asyncStarted())
                .andReturn();
        started.getAsyncResult(10_000L);
        mockMvc.perform(asyncDispatch(started)).andExpect(status().isOk());

        assertTrue(runRepository.findById("run-agui-live-1").isPresent());

        // 2. Seed additional runs across dates & statuses for pagination and 7d vs 30d aggregation checks
        Instant now = Instant.now();
        runRepository.upsert(new RunRecord(
                "run-failed-1",
                "thr-usage-1",
                aliceUserId,
                null,
                "failed",
                "gemini-4-hydrogen",
                "{}",
                "{}",
                "TIMEOUT",
                "Upstream timeout",
                RunTokenUsage.of(400, 50, 0, 450, true, 400, 1).toJson(),
                now.minus(1, ChronoUnit.DAYS),
                now.minus(1, ChronoUnit.DAYS).plusSeconds(4),
                now.minus(1, ChronoUnit.DAYS),
                now.minus(1, ChronoUnit.DAYS)));

        runRepository.upsert(new RunRecord(
                "run-old-15d",
                "thr-usage-1",
                aliceUserId,
                null,
                "interrupted",
                "gemma-4-31b-it",
                "{}",
                "{}",
                null,
                null,
                RunTokenUsage.of(1500, 300, 200, 1800, false, 1500, 1).toJson(),
                now.minus(15, ChronoUnit.DAYS),
                now.minus(15, ChronoUnit.DAYS).plusSeconds(2),
                now.minus(15, ChronoUnit.DAYS),
                now.minus(15, ChronoUnit.DAYS)));

        // 3. Verify GET /api/console/usage?days=7 vs days=30
        mockMvc.perform(get("/api/console/usage")
                        .param("days", "7")
                        .header(HttpHeaders.AUTHORIZATION, "Bearer " + aliceToken))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.period_days").value(7))
                .andExpect(jsonPath("$.totals.runs").value(2))
                .andExpect(jsonPath("$.totals.input_tokens").value(1200))
                .andExpect(jsonPath("$.totals.output_tokens").value(250))
                .andExpect(jsonPath("$.totals.cached_tokens").value(150))
                .andExpect(jsonPath("$.totals.total_tokens").value(1450))
                .andExpect(jsonPath("$.daily", hasSize(7)))
                .andExpect(jsonPath("$.models", hasSize(2)));

        mockMvc.perform(get("/api/console/usage")
                        .param("days", "30")
                        .header(HttpHeaders.AUTHORIZATION, "Bearer " + aliceToken))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.period_days").value(30))
                .andExpect(jsonPath("$.totals.runs").value(3))
                .andExpect(jsonPath("$.totals.total_tokens").value(3250))
                .andExpect(jsonPath("$.daily", hasSize(30)))
                .andExpect(jsonPath("$.models", hasSize(3)));

        // User isolation: bob sees 0 runs
        mockMvc.perform(get("/api/console/usage")
                        .param("days", "30")
                        .header(HttpHeaders.AUTHORIZATION, "Bearer " + bobToken))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.totals.runs").value(0));

        // 4. Verify GET /api/console/runs pagination & status filtering
        mockMvc.perform(get("/api/console/runs")
                        .param("page", "1")
                        .param("size", "2")
                        .header(HttpHeaders.AUTHORIZATION, "Bearer " + aliceToken))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.total").value(3))
                .andExpect(jsonPath("$.page").value(1))
                .andExpect(jsonPath("$.size").value(2))
                .andExpect(jsonPath("$.has_more").value(true))
                .andExpect(jsonPath("$.items", hasSize(2)))
                .andExpect(jsonPath("$.items[0].run_id").value("run-agui-live-1"))
                .andExpect(jsonPath("$.items[0].thread_title").value("Quarterly Research"));

        mockMvc.perform(get("/api/console/runs")
                        .param("page", "1")
                        .param("size", "20")
                        .param("status", "failed")
                        .header(HttpHeaders.AUTHORIZATION, "Bearer " + aliceToken))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.total").value(1))
                .andExpect(jsonPath("$.items[0].run_id").value("run-failed-1"))
                .andExpect(jsonPath("$.items[0].error_message").value("Upstream timeout"));

        // 5. Verify GET /api/threads/{threadId}/usage & user isolation
        mockMvc.perform(get("/api/threads/thr-usage-1/usage")
                        .param("model_name", "gemini-3.5-flash-lite")
                        .header(HttpHeaders.AUTHORIZATION, "Bearer " + aliceToken))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.thread_id").value("thr-usage-1"))
                .andExpect(jsonPath("$.model_name").value("gemini-3.5-flash-lite"))
                .andExpect(jsonPath("$.context_window").value(1_048_576))
                .andExpect(jsonPath("$.runs_count").value(3))
                .andExpect(jsonPath("$.totals.total_tokens").value(3250))
                .andExpect(jsonPath("$.context_tokens").value(greaterThan(0)));

        mockMvc.perform(get("/api/threads/thr-usage-1/usage").header(HttpHeaders.AUTHORIZATION, "Bearer " + bobToken))
                .andExpect(status().isNotFound());

        // 6. Verify GET /api/threads/{threadId}/changes: added, modified diff, sensitive ignored, large skipped
        Path outputsDir = workspaceFileStore.threadArtifactsDir("thr-usage-1");
        Path uploadsDir = workspaceFileStore.threadUploadsDir("thr-usage-1");
        Files.createDirectories(outputsDir);
        Files.createDirectories(uploadsDir);

        // Upload baseline + modified output with same filename
        Files.writeString(uploadsDir.resolve("report.md"), "# Report\nLine A\nLine B\n", StandardCharsets.UTF_8);
        Files.writeString(
                outputsDir.resolve("report.md"), "# Report\nLine A\nLine B updated\nLine C\n", StandardCharsets.UTF_8);
        // Brand-new CSV output
        Files.writeString(outputsDir.resolve("metrics.csv"), "metric,value\nlatency,42\n", StandardCharsets.UTF_8);
        // Sensitive files must be ignored completely
        Files.writeString(outputsDir.resolve(".env"), "SECRET_KEY=topsecret\n", StandardCharsets.UTF_8);
        Files.writeString(outputsDir.resolve("private.pem"), "-----BEGIN KEY-----\n", StandardCharsets.UTF_8);
        // Oversized text file (>256KB) should be marked truncated without reading full diff
        Files.write(outputsDir.resolve("huge.log"), "x".repeat(270 * 1024).getBytes(StandardCharsets.UTF_8));

        MvcResult changesRes = mockMvc.perform(get("/api/threads/thr-usage-1/changes")
                        .header(HttpHeaders.AUTHORIZATION, "Bearer " + aliceToken))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.thread_id").value("thr-usage-1"))
                .andExpect(jsonPath("$.summary.ignored_sensitive").value(2))
                .andExpect(jsonPath("$.summary.ignored_large").value(1))
                .andExpect(jsonPath("$.summary.modified").value(1))
                .andReturn();

        JsonNode changesJson = objectMapper.readTree(changesRes.getResponse().getContentAsString());
        JsonNode reportChange = null;
        JsonNode hugeChange = null;
        for (JsonNode node : changesJson.get("changes")) {
            String p = node.get("path").asText();
            assertTrue(!p.endsWith(".env") && !p.endsWith(".pem"), "Sensitive file leaked: " + p);
            if ("outputs/report.md".equals(p)) {
                reportChange = node;
            }
            if ("outputs/huge.log".equals(p)) {
                hugeChange = node;
            }
        }
        assertTrue(reportChange != null);
        assertEquals("modified", reportChange.get("status").asText());
        assertEquals(2, reportChange.get("additions").asInt());
        assertEquals(1, reportChange.get("deletions").asInt());
        assertTrue(reportChange.get("diff").asText().contains("-Line B"));
        assertTrue(reportChange.get("diff").asText().contains("+Line B updated"));

        assertTrue(hugeChange != null);
        assertTrue(hugeChange.get("truncated").asBoolean());
        assertEquals("file_too_large", hugeChange.get("skipped_reason").asText());

        // Cross-user isolation & invalid threadId traversal guard
        mockMvc.perform(get("/api/threads/thr-usage-1/changes").header(HttpHeaders.AUTHORIZATION, "Bearer " + bobToken))
                .andExpect(status().isNotFound());
        mockMvc.perform(get("/api/threads/..bad..id/changes").header(HttpHeaders.AUTHORIZATION, "Bearer " + aliceToken))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.message", containsString("Invalid threadId")));

        // 5. Internal DAG / scheduled-task runs count toward token usage without polluting user thread lists
        runRecorder.recordRun(new RunRecorder.RecordedRun(
                "run-team-step-a",
                "team:team-demo:step-a",
                aliceUserId,
                "research-analyst",
                "completed",
                "gemini-4-hydrogen",
                120,
                40,
                0,
                160,
                120,
                1,
                false,
                now,
                now.plusSeconds(1),
                null,
                null));
        runRecorder.recordRun(new RunRecorder.RecordedRun(
                "run-sched-1",
                "sched:task-demo-1",
                aliceUserId,
                "general-assistant",
                "completed",
                "gemini-4-hydrogen",
                90,
                30,
                0,
                120,
                90,
                1,
                false,
                now,
                now.plusSeconds(1),
                null,
                null));

        mockMvc.perform(get("/api/console/usage")
                        .param("days", "7")
                        .header(HttpHeaders.AUTHORIZATION, "Bearer " + aliceToken))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.totals.runs").value(4))
                .andExpect(jsonPath("$.totals.total_tokens").value(1730));

        mockMvc.perform(get("/api/threads").header(HttpHeaders.AUTHORIZATION, "Bearer " + aliceToken))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.threads", hasSize(1)))
                .andExpect(jsonPath("$.threads[0].thread_id").value("thr-usage-1"));

        mockMvc.perform(get("/api/features"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.scheduler_enabled").isBoolean())
                .andExpect(jsonPath("$.proactive_im_dispatch_enabled").isBoolean());
    }

    @TestConfiguration
    static class UsageStubLlmConfig {

        @Bean
        @Primary
        WakerLlmModelFactory usageStubModelFactory(
                WakerRuntimeProperties properties, PriorityLlmLimiter limiter, LlmMetricsRecorder metricsRecorder) {
            return modelName -> {
                String resolved = (modelName == null || modelName.isBlank()) ? properties.defaultModel() : modelName;
                Model delegate = new Model() {
                    @Override
                    public Flux<ChatResponse> stream(
                            List<Msg> messages, List<ToolSchema> tools, GenerateOptions options) {
                        return Flux.just(ChatResponse.builder()
                                .content(List.of(TextBlock.builder()
                                        .text("Q4 metrics analyzed successfully.")
                                        .build()))
                                .usage(new ChatUsage(800, 200, 150, 0.35))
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
}
