package com.waker.server.approval;

import static org.hamcrest.Matchers.greaterThanOrEqualTo;
import static org.hamcrest.Matchers.hasSize;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.waker.common.limiter.PriorityLlmLimiter;
import com.waker.runtime.config.WakerRuntimeProperties;
import com.waker.runtime.llm.LlmMetricsRecorder;
import com.waker.runtime.llm.PriorityGuardedModel;
import com.waker.runtime.llm.WakerLlmModelFactory;
import com.waker.storage.approval.JdbcToolApprovalRepository;
import com.waker.storage.approval.ToolApprovalRecord;
import com.waker.storage.approval.ToolApprovalRepository;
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
import java.nio.file.Files;
import java.nio.file.Path;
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
import org.springframework.test.annotation.DirtiesContext;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.MvcResult;
import reactor.core.publisher.Flux;

@SpringBootTest(
        webEnvironment = SpringBootTest.WebEnvironment.MOCK,
        properties = {
            "spring.datasource.url=jdbc:h2:mem:waker_s11_it;MODE=PostgreSQL;DATABASE_TO_LOWER=TRUE;DB_CLOSE_DELAY=-1",
            "spring.datasource.driver-class-name=org.h2.Driver",
            "spring.datasource.username=sa",
            "spring.datasource.password=",
            "spring.flyway.enabled=true",
            "spring.autoconfigure.exclude=org.springframework.boot.autoconfigure.data.redis.RedisAutoConfiguration,"
                    + "org.springframework.boot.autoconfigure.data.redis.RedisRepositoriesAutoConfiguration",
            "waker.auth.enabled=true",
            "waker.auth.jwt-secret=s11-hitl-team-integration-test-secret-key-32b",
            "waker.auth.allow-registration=true",
            "waker.runtime.default-model=s11-test-model",
            "waker.runtime.state-store.type=memory",
            "waker.runtime.studio.enabled=false",
            "waker.proactive.scheduler-enabled=false"
        })
@AutoConfigureMockMvc
@DirtiesContext(classMode = DirtiesContext.ClassMode.AFTER_CLASS)
class ToolApprovalAndTeamIntegrationTest {

    @TempDir
    static Path sharedTempDir;

    @DynamicPropertySource
    static void dynamicProperties(DynamicPropertyRegistry registry) {
        registry.add(
                "waker.runtime.workspace-root",
                () -> sharedTempDir.resolve("ws").toString());
        registry.add(
                "waker.workspace.data-dir",
                () -> sharedTempDir.resolve("ws-data").toString());
    }

    @Autowired
    private MockMvc mockMvc;

    @Autowired
    private ObjectMapper objectMapper;

    @Autowired
    private ToolApprovalRepository approvalRepository;

    @Test
    void enforcesAuthOwnershipHitlApprovalLifecycleAndAntiSelfReviewTeamCollaboration() throws Exception {
        assertInstanceOf(JdbcToolApprovalRepository.class, approvalRepository);

        // 1. Unauthenticated requests rejected with 401
        mockMvc.perform(get("/api/approvals")).andExpect(status().isUnauthorized());
        mockMvc.perform(get("/api/teams/tasks")).andExpect(status().isUnauthorized());

        // 2. Initialize admin and register alice & bob
        String adminToken = obtainToken(
                "/api/auth/initialize",
                "{\"username\":\"s11admin\",\"email\":\"admin@s11.local\",\"password\":\"AdminPass123!\"}");
        String aliceToken = obtainToken(
                "/api/auth/register",
                "{\"username\":\"alice\",\"email\":\"alice@s11.local\",\"password\":\"AlicePass123!\"}");
        String bobToken = obtainToken(
                "/api/auth/register",
                "{\"username\":\"bob\",\"email\":\"bob@s11.local\",\"password\":\"BobPass123!\"}");

        // 3. Create HITL-enabled ops employee with shell & filesystem
        mockMvc.perform(
                        post("/api/employees")
                                .header(HttpHeaders.AUTHORIZATION, "Bearer " + adminToken)
                                .contentType(MediaType.APPLICATION_JSON)
                                .content(
                                        """
                                {
                                  "employee_id": "hitl-sre",
                                  "employee_no": "EMP-S11-1",
                                  "name": "HITL SRE",
                                  "role": "SRE Executor",
                                  "allowed_tools": ["filesystem", "shell"],
                                  "interrupt_on": ["bash", "write_file"],
                                  "enabled": true
                                }
                                """))
                .andExpect(status().isCreated());

        // 4. Alice runs HITL-guarded bash command -> 202 TOOL_APPROVAL_REQUIRED
        MvcResult execSuspend = mockMvc.perform(
                        post("/api/approvals/execute")
                                .header(HttpHeaders.AUTHORIZATION, "Bearer " + aliceToken)
                                .contentType(MediaType.APPLICATION_JSON)
                                .content(
                                        """
                                {
                                  "employee_id": "hitl-sre",
                                  "session_id": "ses-api-hitl-1",
                                  "prompt": "[RUN_SAFE_BASH] Create server marker file"
                                }
                                """))
                .andExpect(status().isAccepted())
                .andExpect(jsonPath("$.code").value("TOOL_APPROVAL_REQUIRED"))
                .andExpect(jsonPath("$.status").value("approval_required"))
                .andExpect(jsonPath("$.pending_approvals", hasSize(1)))
                .andExpect(jsonPath("$.pending_approvals[0].tool_name").value("bash"))
                .andExpect(jsonPath("$.pending_approvals[0].risk_level").value("high"))
                .andReturn();

        JsonNode suspendJson = objectMapper.readTree(execSuspend.getResponse().getContentAsString());
        String approvalId =
                suspendJson.get("pending_approvals").get(0).get("approval_id").asText();

        Path markerPath = sharedTempDir.resolve("ws/employees/hitl-sre/api-approved.txt");
        assertTrue(Files.notExists(markerPath), "Tool must not run before approval");

        // 5. Pending listing, session listing, and cross-user isolation (Bob -> 403)
        mockMvc.perform(get("/api/approvals").header(HttpHeaders.AUTHORIZATION, "Bearer " + aliceToken))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.total").value(1))
                .andExpect(jsonPath("$.approvals[0].approval_id").value(approvalId));

        mockMvc.perform(get("/api/approvals").header(HttpHeaders.AUTHORIZATION, "Bearer " + bobToken))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.total").value(0));

        mockMvc.perform(get("/api/approvals/" + approvalId).header(HttpHeaders.AUTHORIZATION, "Bearer " + bobToken))
                .andExpect(status().isForbidden());

        mockMvc.perform(get("/api/approvals/session/ses-api-hitl-1")
                        .header(HttpHeaders.AUTHORIZATION, "Bearer " + bobToken))
                .andExpect(status().isForbidden());

        mockMvc.perform(post("/api/approvals/" + approvalId + "/approve")
                        .header(HttpHeaders.AUTHORIZATION, "Bearer " + bobToken)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"note\":\"hijack\"}"))
                .andExpect(status().isForbidden());

        // 6. Alice approves -> 200 OK, tool executes on disk, duplicate approve -> 409 CONFLICT
        mockMvc.perform(post("/api/approvals/" + approvalId + "/approve")
                        .header(HttpHeaders.AUTHORIZATION, "Bearer " + aliceToken)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"note\":\"Looks safe\"}"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.status").value("completed"))
                .andExpect(jsonPath("$.tool_executed").value(true))
                .andExpect(jsonPath("$.decided_approval.status").value("approved"))
                .andExpect(
                        jsonPath("$.reply_text").value(org.hamcrest.Matchers.containsString("Approved bash finished")));

        assertTrue(Files.exists(markerPath), "Approved bash must create marker file");
        assertTrue(Files.readString(markerPath, StandardCharsets.UTF_8).contains("API_HITL_OK"));

        mockMvc.perform(post("/api/approvals/" + approvalId + "/approve")
                        .header(HttpHeaders.AUTHORIZATION, "Bearer " + aliceToken)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"note\":\"Duplicate\"}"))
                .andExpect(status().isConflict());

        // 6b. Revoke session approval grants (cross-user -> 403, owner -> revokes approved, empty session -> 0)
        mockMvc.perform(post("/api/approvals/session/ses-api-hitl-1/revoke-grants")
                        .header(HttpHeaders.AUTHORIZATION, "Bearer " + bobToken))
                .andExpect(status().isForbidden());

        mockMvc.perform(post("/api/approvals/session/ses-api-hitl-1/revoke-grants")
                        .header(HttpHeaders.AUTHORIZATION, "Bearer " + aliceToken))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.session_id").value("ses-api-hitl-1"))
                .andExpect(jsonPath("$.revoked_count").value(1))
                .andExpect(jsonPath("$.status").value("revoked"));
        assertEquals(
                "revoked",
                approvalRepository.findById(approvalId).orElseThrow().status());

        mockMvc.perform(post("/api/approvals/session/ses-empty-no-grants/revoke-grants")
                        .header(HttpHeaders.AUTHORIZATION, "Bearer " + aliceToken))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.session_id").value("ses-empty-no-grants"))
                .andExpect(jsonPath("$.revoked_count").value(0))
                .andExpect(jsonPath("$.status").value("revoked"));

        // 7. Critical rm -rf command -> 202 (critical) -> Reject -> 200 (tool_executed=false)
        MvcResult critSuspend = mockMvc.perform(
                        post("/api/approvals/execute")
                                .header(HttpHeaders.AUTHORIZATION, "Bearer " + aliceToken)
                                .contentType(MediaType.APPLICATION_JSON)
                                .content(
                                        """
                                {
                                  "employee_id": "hitl-sre",
                                  "session_id": "ses-api-hitl-2",
                                  "prompt": "[RUN_CRITICAL_RM] Clean up workspace"
                                }
                                """))
                .andExpect(status().isAccepted())
                .andExpect(jsonPath("$.pending_approvals[0].risk_level").value("critical"))
                .andReturn();
        String critApprovalId = objectMapper
                .readTree(critSuspend.getResponse().getContentAsString())
                .get("pending_approvals")
                .get(0)
                .get("approval_id")
                .asText();

        mockMvc.perform(post("/api/approvals/" + critApprovalId + "/reject")
                        .header(HttpHeaders.AUTHORIZATION, "Bearer " + aliceToken)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"note\":\"rm -rf prohibited\"}"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.status").value("rejected"))
                .andExpect(jsonPath("$.tool_executed").value(false))
                .andExpect(jsonPath("$.decided_approval.status").value("rejected"))
                .andExpect(jsonPath("$.reply_text").value(org.hamcrest.Matchers.containsString("Aborted")));

        // 8. Expiry sweep endpoint marks stale pending approvals as expired
        Instant stale = Instant.now().minusSeconds(120);
        approvalRepository.create(new ToolApprovalRecord(
                "apr-stale-api",
                "ses-stale",
                "run-stale",
                "hitl-sre",
                approvalRepository.findById(approvalId).orElseThrow().userId(),
                "tc-stale",
                "bash",
                "{}",
                "high",
                "pending",
                null,
                "",
                stale,
                null,
                stale.minusSeconds(60),
                stale.minusSeconds(60)));
        mockMvc.perform(post("/api/approvals/expire").header(HttpHeaders.AUTHORIZATION, "Bearer " + adminToken))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.expired_count", greaterThanOrEqualTo(1)));
        assertEquals(
                "expired",
                approvalRepository.findById("apr-stale-api").orElseThrow().status());

        // 9. Team Collaboration REST API: self-review rejection (409), DAG + rework loop, and ownership isolation
        mockMvc.perform(
                        post("/api/teams/review")
                                .header(HttpHeaders.AUTHORIZATION, "Bearer " + aliceToken)
                                .contentType(MediaType.APPLICATION_JSON)
                                .content(
                                        """
                                {
                                  "assignee_employee_id": "ops-oncall",
                                  "reviewer_employee_id": "ops-oncall",
                                  "objective": "Self-review should be blocked",
                                  "artifact": "Everything is great"
                                }
                                """))
                .andExpect(status().isConflict())
                .andExpect(jsonPath("$.error").value("CONFLICT"));

        mockMvc.perform(
                        post("/api/teams/tasks")
                                .header(HttpHeaders.AUTHORIZATION, "Bearer " + aliceToken)
                                .contentType(MediaType.APPLICATION_JSON)
                                .content(
                                        """
                                {
                                  "title": "Illegal Self Review Task",
                                  "objective": "Should fail immediately",
                                  "subtasks": [
                                    {
                                      "title": "Sub 1",
                                      "description": "Work",
                                      "assignee_employee_id": "ops-oncall",
                                      "reviewer_employee_id": "ops-oncall"
                                    }
                                  ]
                                }
                                """))
                .andExpect(status().isConflict());

        // Valid multi-employee DAG with rework round on sub-1 -> COMPLETED
        MvcResult teamRes = mockMvc.perform(
                        post("/api/teams/tasks")
                                .header(HttpHeaders.AUTHORIZATION, "Bearer " + aliceToken)
                                .contentType(MediaType.APPLICATION_JSON)
                                .content(
                                        """
                                {
                                  "title": "API Reliability Audit",
                                  "objective": "Collect metrics and synthesize remediation report",
                                  "coordinator_employee_id": "general-assistant",
                                  "max_review_rounds": 3,
                                  "subtasks": [
                                    {
                                      "subtask_id": "s1",
                                      "title": "Metrics Collection",
                                      "description": "Gather API P99 latency",
                                      "assignee_employee_id": "ops-oncall",
                                      "reviewer_employee_id": "research-analyst"
                                    },
                                    {
                                      "subtask_id": "s2",
                                      "title": "Executive Summary",
                                      "description": "Summarize findings",
                                      "assignee_employee_id": "general-assistant",
                                      "depends_on": ["s1"]
                                    }
                                  ]
                                }
                                """))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.status").value("COMPLETED"))
                .andExpect(jsonPath("$.subtasks", hasSize(2)))
                .andExpect(jsonPath("$.subtasks[0].review_rounds").value(2))
                .andExpect(jsonPath("$.handoffs", hasSize(greaterThanOrEqualTo(5))))
                .andExpect(jsonPath("$.timeline", hasSize(greaterThanOrEqualTo(4))))
                .andReturn();

        JsonNode teamJson = objectMapper.readTree(teamRes.getResponse().getContentAsString());
        String teamTaskId = teamJson.get("task_id").asText();
        assertNotEquals(
                teamJson.get("subtasks").get(1).get("assignee_employee_id").asText(),
                teamJson.get("subtasks").get(1).get("reviewer_employee_id").asText());

        // Ownership isolation on /api/teams/tasks
        mockMvc.perform(get("/api/teams/tasks/" + teamTaskId).header(HttpHeaders.AUTHORIZATION, "Bearer " + bobToken))
                .andExpect(status().isForbidden());
        mockMvc.perform(get("/api/teams/tasks").header(HttpHeaders.AUTHORIZATION, "Bearer " + bobToken))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.total").value(0));
        mockMvc.perform(get("/api/teams/tasks/" + teamTaskId).header(HttpHeaders.AUTHORIZATION, "Bearer " + aliceToken))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.task_id").value(teamTaskId));
        mockMvc.perform(get("/api/teams/tasks").header(HttpHeaders.AUTHORIZATION, "Bearer " + adminToken))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.total").value(1));

        // Standalone peer review auto-selects an independent reviewer
        MvcResult standaloneReview = mockMvc.perform(
                        post("/api/teams/review")
                                .header(HttpHeaders.AUTHORIZATION, "Bearer " + aliceToken)
                                .contentType(MediaType.APPLICATION_JSON)
                                .content(
                                        """
                                {
                                  "assignee_employee_id": "ops-oncall",
                                  "objective": "Verify postmortem report",
                                  "acceptance_criteria": "Must contain root cause and P99 numbers",
                                  "artifact": "Root cause identified; P99=110ms verified."
                                }
                                """))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.verdict").value("APPROVED"))
                .andReturn();
        String chosenReviewer = objectMapper
                .readTree(standaloneReview.getResponse().getContentAsString())
                .get("reviewer_employee_id")
                .asText();
        assertNotEquals("ops-oncall", chosenReviewer);
    }

    private String obtainToken(String path, String payload) throws Exception {
        MvcResult res = mockMvc.perform(
                        post(path).contentType(MediaType.APPLICATION_JSON).content(payload))
                .andExpect(status().isOk())
                .andReturn();
        return objectMapper
                .readTree(res.getResponse().getContentAsString())
                .get("access_token")
                .asText();
    }

    @TestConfiguration
    static class StubConfig {

        private static final AtomicInteger OPS_SEQ = new AtomicInteger();

        @Bean
        @Primary
        WakerLlmModelFactory stubS11ModelFactory(
                WakerRuntimeProperties properties, PriorityLlmLimiter limiter, LlmMetricsRecorder metricsRecorder) {
            return modelName -> {
                String resolved = (modelName == null || modelName.isBlank()) ? properties.defaultModel() : modelName;
                Model delegate = new Model() {
                    @Override
                    public Flux<ChatResponse> stream(
                            List<Msg> messages, List<ToolSchema> tools, GenerateOptions options) {
                        String sys = messages.stream()
                                .filter(m -> m.getRole() == MsgRole.SYSTEM)
                                .map(Msg::getTextContent)
                                .findFirst()
                                .orElse("");
                        String lastUser = messages.stream()
                                .filter(m -> m.getRole() == MsgRole.USER)
                                .reduce((a, b) -> b)
                                .map(Msg::getTextContent)
                                .orElse("");
                        List<ToolResultBlock> toolResults = messages.stream()
                                .flatMap(m -> m.getContentBlocks(ToolResultBlock.class).stream())
                                .toList();

                        if (lastUser.contains("[RUN_SAFE_BASH]")) {
                            if (toolResults.isEmpty()) {
                                return Flux.just(ChatResponse.builder()
                                        .content(List.of(ToolUseBlock.builder()
                                                .id("api-tc-safe-1")
                                                .name("bash")
                                                .input(Map.of("command", "echo API_HITL_OK > api-approved.txt"))
                                                .build()))
                                        .finishReason("tool_calls")
                                        .build());
                            }
                            return Flux.just(ChatResponse.builder()
                                    .content(List.of(TextBlock.builder()
                                            .text("Approved bash finished: "
                                                    + toolResults
                                                            .get(toolResults.size() - 1)
                                                            .getOutput())
                                            .build()))
                                    .finishReason("stop")
                                    .build());
                        }

                        if (lastUser.contains("[RUN_CRITICAL_RM]")) {
                            if (toolResults.isEmpty()) {
                                return Flux.just(ChatResponse.builder()
                                        .content(List.of(ToolUseBlock.builder()
                                                .id("api-tc-rm-1")
                                                .name("bash")
                                                .input(Map.of("command", "rm -rf /tmp/danger"))
                                                .build()))
                                        .finishReason("tool_calls")
                                        .build());
                            }
                            return Flux.just(ChatResponse.builder()
                                    .content(List.of(TextBlock.builder()
                                            .text("Aborted critical operation: "
                                                    + toolResults
                                                            .get(toolResults.size() - 1)
                                                            .getOutput())
                                            .build()))
                                    .finishReason("stop")
                                    .build());
                        }

                        if (lastUser.contains("Independent Peer Reviewer")) {
                            if (lastUser.contains("DRAFT_WITHOUT_METRICS")) {
                                return Flux.just(ChatResponse.builder()
                                        .content(List.of(TextBlock.builder()
                                                .text(
                                                        "{\"verdict\":\"CHANGES_REQUESTED\",\"score\":55,\"issues\":[\"Missing P99\"],\"comment\":\"Include P99\"}")
                                                .build()))
                                        .finishReason("stop")
                                        .build());
                            }
                            return Flux.just(ChatResponse.builder()
                                    .content(List.of(TextBlock.builder()
                                            .text(
                                                    "{\"verdict\":\"APPROVED\",\"score\":94,\"issues\":[],\"comment\":\"Approved by independent peer\"}")
                                            .build()))
                                    .finishReason("stop")
                                    .build());
                        }

                        if (sys.contains("ops-oncall")) {
                            int attempt = OPS_SEQ.incrementAndGet();
                            String text = attempt == 1 ? "DRAFT_WITHOUT_METRICS" : "VERIFIED_METRICS: P99=115ms";
                            return Flux.just(ChatResponse.builder()
                                    .content(List.of(
                                            TextBlock.builder().text(text).build()))
                                    .finishReason("stop")
                                    .build());
                        }

                        return Flux.just(ChatResponse.builder()
                                .content(List.of(TextBlock.builder()
                                        .text("Team deliverable complete for: " + lastUser)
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
}
