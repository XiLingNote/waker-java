package com.waker.server;

import static org.hamcrest.Matchers.nullValue;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.asyncDispatch;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.patch;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.content;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.request;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.waker.common.limiter.PriorityLlmLimiter;
import com.waker.runtime.config.WakerRuntimeProperties;
import com.waker.runtime.llm.LlmMetricsRecorder;
import com.waker.runtime.llm.PriorityGuardedModel;
import com.waker.runtime.llm.WakerLlmModelFactory;
import com.waker.storage.approval.ToolApprovalRecord;
import com.waker.storage.approval.ToolApprovalRepository;
import com.waker.storage.user.UserRepository;
import io.agentscope.core.message.Msg;
import io.agentscope.core.message.MsgRole;
import io.agentscope.core.message.TextBlock;
import io.agentscope.core.message.ToolResultBlock;
import io.agentscope.core.message.ToolUseBlock;
import io.agentscope.core.model.ChatResponse;
import io.agentscope.core.model.GenerateOptions;
import io.agentscope.core.model.Model;
import io.agentscope.core.model.ToolSchema;
import java.nio.file.Path;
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
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.MvcResult;
import reactor.core.publisher.Flux;

/**
 * End-to-end integration test (InMemory profile) verifying:
 * <ul>
 *   <li>Persisting decoupled 7-key user preferences via {@link UserRepository};</li>
 *   <li>AG-UI {@code forwardedProps} propagation of {@code mode}, {@code modelName}, {@code reasoningEffort} (local
 *       context only, never forwarded to LLM options), and {@code approvalMode} ({@code ask}/{@code auto}/{@code full});</li>
 *   <li>Session grant revocation endpoint {@code POST /api/approvals/session/{sessionId}/revoke-grants}.</li>
 * </ul>
 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.MOCK)
@AutoConfigureMockMvc
@ActiveProfiles("test")
@DirtiesContext(classMode = DirtiesContext.ClassMode.AFTER_CLASS)
class PreferencesAndAguiTierIntegrationTest {

    @TempDir
    static Path tempDir;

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

    @Autowired
    private UserRepository userRepository;

    @Autowired
    private ToolApprovalRepository approvalRepository;

    @Test
    void persistsPreferencesAndPropagatesAguiTierModelAndApprovalMode() throws Exception {
        // 1. Initialize user
        MvcResult init = mockMvc.perform(post("/api/auth/initialize")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"username\":\"tier_user\",\"password\":\"TierPass123!\"}"))
                .andExpect(status().isOk())
                .andReturn();
        String token = objectMapper
                .readTree(init.getResponse().getContentAsString())
                .get("access_token")
                .asText();
        String userId = objectMapper
                .readTree(init.getResponse().getContentAsString())
                .get("user")
                .get("id")
                .asText();
        String auth = "Bearer " + token;

        // 2. Patch and read decoupled preferences (backed by UserRepository)
        mockMvc.perform(
                        patch("/api/auth/preferences")
                                .header(HttpHeaders.AUTHORIZATION, auth)
                                .header("X-Expected-User-Id", userId)
                                .contentType(MediaType.APPLICATION_JSON)
                                .content(
                                        """
                                {
                                  "workspace_mode": "research",
                                  "mode": "pro",
                                  "model_name": "gemini-4-hydrogen",
                                  "reasoning_effort": "medium",
                                  "theme": "dark",
                                  "locale": "zh-CN",
                                  "notification_enabled": false
                                }
                                """))
                .andExpect(status().isNoContent());

        mockMvc.perform(get("/api/auth/preferences")
                        .header(HttpHeaders.AUTHORIZATION, auth)
                        .header("X-Expected-User-Id", userId))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.workspace_mode").value("research"))
                .andExpect(jsonPath("$.mode").value("pro"))
                .andExpect(jsonPath("$.model_name").value("gemini-4-hydrogen"))
                .andExpect(jsonPath("$.reasoning_effort").value("medium"))
                .andExpect(jsonPath("$.theme").value("dark"))
                .andExpect(jsonPath("$.locale").value("zh-CN"))
                .andExpect(jsonPath("$.notification_enabled").value(false));

        String storedJson = userRepository.findPreferencesJson(userId).orElseThrow();
        assertTrue(storedJson.contains("\"workspace_mode\":\"research\""));
        assertTrue(storedJson.contains("\"mode\":\"pro\""));

        // Clear a single preference key using null
        mockMvc.perform(patch("/api/auth/preferences")
                        .header(HttpHeaders.AUTHORIZATION, auth)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"model_name\":null}"))
                .andExpect(status().isNoContent());

        mockMvc.perform(get("/api/auth/preferences").header(HttpHeaders.AUTHORIZATION, auth))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.model_name").value(nullValue()))
                .andExpect(jsonPath("$.mode").value("pro"));

        // 3. Create an employee with filesystem & shell tools
        mockMvc.perform(
                        post("/api/employees")
                                .header(HttpHeaders.AUTHORIZATION, auth)
                                .contentType(MediaType.APPLICATION_JSON)
                                .content(
                                        """
                                {
                                  "id": "tier-researcher",
                                  "name": "Tier Researcher",
                                  "role": "Researcher",
                                  "allowed_tools": ["filesystem", "shell"],
                                  "max_steps": 6,
                                  "enabled": true
                                }
                                """))
                .andExpect(status().isCreated());

        // 4. AG-UI turn with mode=ultra, modelName=gemini-4-hydrogen, reasoningEffort=high
        String tierPayload =
                """
                {
                  "threadId": "thr-agui-tier-1",
                  "runId": "run-tier-1",
                  "forwardedProps": {
                    "mode": "ultra",
                    "modelName": "gemini-4-hydrogen",
                    "reasoningEffort": "high",
                    "approvalMode": "auto"
                  },
                  "messages": [
                    {"id": "m1", "role": "user", "content": "INSPECT_TIER_AND_MODEL"}
                  ]
                }
                """;
        String tierSse = executeAguiSsePost("/agui/run/tier-researcher", auth, tierPayload);
        assertTrue(tierSse.contains("RUN_FINISHED"), "Expected RUN_FINISHED: " + tierSse);
        assertTrue(tierSse.contains("MODE_OK:ultra"), "Expected ultra mode injected in system prompt: " + tierSse);
        assertTrue(tierSse.contains("EFFORT_HINT_OK:high"), "Expected local effort hint: " + tierSse);
        assertTrue(tierSse.contains("MODEL_OVERRIDE_OK:gemini-4-hydrogen"), "Expected model override: " + tierSse);
        assertTrue(tierSse.contains("NO_LLM_REASONING_EFFORT"), "reasoning_effort must not leak to LLM: " + tierSse);

        // 5. AG-UI turn with approvalMode=ask intercepts write_file into pending tool_approval_requests
        String askPayload =
                """
                {
                  "threadId": "thr-agui-ask-1",
                  "runId": "run-ask-1",
                  "forwardedProps": {
                    "mode": "pro",
                    "approvalMode": "ask"
                  },
                  "messages": [
                    {"id": "m2", "role": "user", "content": "TRIGGER_WRITE_FILE"}
                  ]
                }
                """;
        executeAguiSsePost("/agui/run/tier-researcher", auth, askPayload);
        List<ToolApprovalRecord> askPending = approvalRepository.listBySession("thr-agui-ask-1");
        assertEquals(1, askPending.size());
        assertEquals("pending", askPending.get(0).status());
        assertEquals("write_file", askPending.get(0).toolName());

        // 6. AG-UI turn with approvalMode=full skips per-run write_file interception
        String fullPayload =
                """
                {
                  "threadId": "thr-agui-full-1",
                  "runId": "run-full-1",
                  "forwardedProps": {
                    "mode": "flash",
                    "approvalMode": "full"
                  },
                  "messages": [
                    {"id": "m3", "role": "user", "content": "TRIGGER_WRITE_FILE"}
                  ]
                }
                """;
        String fullSse = executeAguiSsePost("/agui/run/tier-researcher", auth, fullPayload);
        assertTrue(fullSse.contains("WRITE_COMPLETED"), "Expected write_file completed under full mode: " + fullSse);
        assertTrue(approvalRepository.listBySession("thr-agui-full-1").isEmpty());

        // 7. Revoke grants endpoint works safely even when session has no approved grants
        mockMvc.perform(post("/api/approvals/session/thr-agui-full-1/revoke-grants")
                        .header(HttpHeaders.AUTHORIZATION, auth))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.session_id").value("thr-agui-full-1"))
                .andExpect(jsonPath("$.revoked_count").value(0))
                .andExpect(jsonPath("$.status").value("revoked"));
    }

    private String executeAguiSsePost(String path, String auth, String body) throws Exception {
        MvcResult started = mockMvc.perform(post(path)
                        .header(HttpHeaders.AUTHORIZATION, auth)
                        .contentType(MediaType.APPLICATION_JSON)
                        .accept(MediaType.TEXT_EVENT_STREAM)
                        .content(body))
                .andExpect(request().asyncStarted())
                .andReturn();
        started.getAsyncResult(10_000L);
        MvcResult completed = mockMvc.perform(asyncDispatch(started))
                .andExpect(status().isOk())
                .andExpect(content().contentTypeCompatibleWith(MediaType.TEXT_EVENT_STREAM))
                .andReturn();
        return completed.getResponse().getContentAsString();
    }

    @TestConfiguration
    static class StubTierLlmConfig {

        private static final AtomicInteger WRITE_SEQ = new AtomicInteger();

        @Bean
        @Primary
        WakerLlmModelFactory stubTierModelFactory(
                WakerRuntimeProperties properties, PriorityLlmLimiter limiter, LlmMetricsRecorder metricsRecorder) {
            return modelName -> {
                String resolved = (modelName == null || modelName.isBlank()) ? properties.defaultModel() : modelName;
                Model delegate = new Model() {
                    @Override
                    public Flux<ChatResponse> stream(
                            List<Msg> messages, List<ToolSchema> tools, GenerateOptions options) {
                        String sysPrompt = messages.stream()
                                .filter(m -> m.getRole() == MsgRole.SYSTEM)
                                .map(Msg::getTextContent)
                                .reduce((a, b) -> a + "\n" + b)
                                .orElse("");
                        String lastUser = messages.stream()
                                .filter(m -> m.getRole() == MsgRole.USER)
                                .reduce((a, b) -> b)
                                .map(Msg::getTextContent)
                                .orElse("");
                        List<ToolResultBlock> toolResults = messages.stream()
                                .flatMap(m -> m.getContentBlocks(ToolResultBlock.class).stream())
                                .toList();

                        if ("INSPECT_TIER_AND_MODEL".equals(lastUser)) {
                            String modeTag = sysPrompt.contains("<execution_mode mode=\"ultra\">")
                                    ? "MODE_OK:ultra"
                                    : "MODE_MISSING";
                            String effortTag = sysPrompt.contains("high") ? "EFFORT_HINT_OK:high" : "EFFORT_MISSING";
                            String modelTag = options != null && options.getModelName() != null
                                    ? "MODEL_OVERRIDE_OK:" + options.getModelName()
                                    : "MODEL_DEFAULT:" + resolved;
                            boolean noLeak = options == null
                                    || (options.getReasoningEffort() == null
                                            && (options.getAdditionalBodyParams() == null
                                                    || !options.getAdditionalBodyParams()
                                                            .containsKey("reasoning_effort")));
                            String leakTag = noLeak ? "NO_LLM_REASONING_EFFORT" : "LEAKED_REASONING_EFFORT";
                            assertFalse(
                                    "LEAKED_REASONING_EFFORT".equals(leakTag),
                                    "reasoning_effort must never reach LLM delegate");
                            return Flux.just(ChatResponse.builder()
                                    .content(List.of(TextBlock.builder()
                                            .text(modeTag + " " + effortTag + " " + modelTag + " " + leakTag)
                                            .build()))
                                    .finishReason("stop")
                                    .build());
                        }

                        if ("TRIGGER_WRITE_FILE".equals(lastUser)) {
                            if (toolResults.isEmpty()) {
                                int idx = WRITE_SEQ.incrementAndGet();
                                return Flux.just(ChatResponse.builder()
                                        .content(List.of(ToolUseBlock.builder()
                                                .id("tc-agui-write-" + idx)
                                                .name("write_file")
                                                .input(Map.of("path", "outputs/tier-" + idx + ".txt", "content", "ok"))
                                                .build()))
                                        .finishReason("tool_calls")
                                        .build());
                            }
                            return Flux.just(ChatResponse.builder()
                                    .content(List.of(TextBlock.builder()
                                            .text("WRITE_COMPLETED")
                                            .build()))
                                    .finishReason("stop")
                                    .build());
                        }

                        return Flux.just(ChatResponse.builder()
                                .content(List.of(TextBlock.builder().text("ok").build()))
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
