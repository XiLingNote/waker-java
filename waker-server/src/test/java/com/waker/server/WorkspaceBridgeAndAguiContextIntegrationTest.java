package com.waker.server;

import static org.hamcrest.Matchers.hasItem;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.asyncDispatch;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.multipart;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.content;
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
import java.util.List;
import java.util.Map;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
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
 * End-to-end verification of:
 * <ul>
 *   <li>AG-UI project context injection ({@code forwardedProps.projectId} &amp; persisted thread binding);</li>
 *   <li>Colon-delimited {@code proactive:<projectId>:<eventId>} threadId support across uploads/artifacts/shares;</li>
 *   <li>Bidirectional thread uploads &amp; sandbox outputs synchronization with the employee sandbox.</li>
 * </ul>
 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.MOCK)
@AutoConfigureMockMvc
@ActiveProfiles("test")
@DirtiesContext(classMode = DirtiesContext.ClassMode.AFTER_CLASS)
class WorkspaceBridgeAndAguiContextIntegrationTest {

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

    @Test
    void injectsProjectContextAndBridgesThreadUploadsAndOutputsWithEmployeeSandbox() throws Exception {
        // 1. Initialize primary user and obtain Bearer token
        MvcResult init = mockMvc.perform(post("/api/auth/initialize")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"username\":\"bridge_user\",\"password\":\"BridgePass123!\"}"))
                .andExpect(status().isOk())
                .andReturn();
        String auth = "Bearer "
                + objectMapper
                        .readTree(init.getResponse().getContentAsString())
                        .get("access_token")
                        .asText();

        // 2. Create project with distinct instructions
        MvcResult projectRes = mockMvc.perform(
                        post("/api/projects")
                                .header(HttpHeaders.AUTHORIZATION, auth)
                                .contentType(MediaType.APPLICATION_JSON)
                                .content(
                                        """
                                {
                                  "name": "Q4 Launch Plan",
                                  "description": "Release coordination",
                                  "instructions": "Always tag deliverables with LAUNCH-Q4-TOKEN."
                                }
                                """))
                .andExpect(status().isCreated())
                .andReturn();
        String projectId = objectMapper
                .readTree(projectRes.getResponse().getContentAsString())
                .get("id")
                .asText();

        // 3. Create an employee with filesystem access
        String empId = "bridge-analyst";
        mockMvc.perform(
                        post("/api/employees")
                                .header(HttpHeaders.AUTHORIZATION, auth)
                                .contentType(MediaType.APPLICATION_JSON)
                                .content(
                                        """
                                {
                                  "id": "bridge-analyst",
                                  "name": "Bridge Analyst",
                                  "role": "Report Writer",
                                  "system_prompt": "Analyze uploaded files and write deliverables.",
                                  "allowed_tools": ["filesystem"],
                                  "max_steps": 8,
                                  "enabled": true
                                }
                                """))
                .andExpect(status().isCreated());

        // 4. Use a colon-namespaced proactive threadId across uploads, AG-UI, artifacts, and share APIs
        String threadId = "proactive:" + projectId + ":evt-001";
        MockMultipartFile uploadFile = new MockMultipartFile(
                "files",
                "metrics.txt",
                MediaType.TEXT_PLAIN_VALUE,
                "revenue=998877\n".getBytes(StandardCharsets.UTF_8));
        mockMvc.perform(multipart("/api/threads/" + threadId + "/uploads")
                        .file(uploadFile)
                        .header(HttpHeaders.AUTHORIZATION, auth))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.success").value(true));

        // 5. Run AG-UI with forwardedProps.projectId: stub LLM reads synced upload and writes outputs/report.md
        String aguiTurn1 =
                """
                {
                  "threadId": "%s",
                  "runId": "run-bridge-1",
                  "forwardedProps": {
                    "projectId": "%s"
                  },
                  "messages": [
                    {"id": "m1", "role": "user", "content": "RUN_BRIDGE_FLOW"}
                  ]
                }
                """
                        .formatted(threadId, projectId);
        String sse1 = executeAguiSsePost("/agui/run/" + empId, auth, aguiTurn1);
        assertTrue(sse1.contains("RUN_FINISHED"), "Expected RUN_FINISHED: " + sse1);
        assertTrue(sse1.contains("PROJECT_CTX_OK"), "Expected injected project context: " + sse1);
        assertTrue(sse1.contains("UPLOAD_READ_OK:revenue=998877"), "Expected sandbox read of uploaded file: " + sse1);

        // 6. Verify artifact generated in sandbox outputs/ is immediately visible and downloadable via Artifact API
        mockMvc.perform(get("/api/threads/" + threadId + "/artifacts").header(HttpHeaders.AUTHORIZATION, auth))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.artifacts[*].path", hasItem("outputs/report.md")));

        MvcResult artifactContent = mockMvc.perform(get("/api/threads/" + threadId + "/artifacts/outputs/report.md")
                        .header(HttpHeaders.AUTHORIZATION, auth))
                .andExpect(status().isOk())
                .andReturn();
        assertEquals(
                "BRIDGE_ARTIFACT_CONTENT",
                artifactContent.getResponse().getContentAsString().trim());

        // 7. Subsequent AG-UI turn without forwardedProps should still inherit persisted project_id binding
        String aguiTurn2 =
                """
                {
                  "threadId": "%s",
                  "runId": "run-bridge-2",
                  "messages": [
                    {"id": "m2", "role": "user", "content": "CHECK_PROJECT_INHERITANCE"}
                  ]
                }
                """
                        .formatted(threadId);
        String sse2 = executeAguiSsePost("/agui/run/" + empId, auth, aguiTurn2);
        assertTrue(sse2.contains("PROJECT_CTX_OK"), "Expected persisted thread project binding inheritance: " + sse2);

        // 8. Thread share creation works seamlessly with colon-namespaced threadId
        MvcResult shareRes = mockMvc.perform(post("/api/threads/" + threadId + "/shares")
                        .header(HttpHeaders.AUTHORIZATION, auth)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"expires_in_seconds\":3600}"))
                .andExpect(status().isCreated())
                .andReturn();
        JsonNode shareJson = objectMapper.readTree(shareRes.getResponse().getContentAsString());
        assertTrue(shareJson.hasNonNull("id"));
        assertTrue(shareJson.hasNonNull("share_token"));

        // 9. Cross-user access with the same threadId must be rejected (404) without leaking or overwriting project
        // binding
        MvcResult regOther = mockMvc.perform(post("/api/auth/register")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"username\":\"bridge_intruder\",\"password\":\"IntruderPass123!\"}"))
                .andExpect(status().isOk())
                .andReturn();
        String otherAuth = "Bearer "
                + objectMapper
                        .readTree(regOther.getResponse().getContentAsString())
                        .get("access_token")
                        .asText();

        MvcResult otherProjRes = mockMvc.perform(post("/api/projects")
                        .header(HttpHeaders.AUTHORIZATION, otherAuth)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"name\":\"Intruder Project\",\"instructions\":\"INTRUDER-TOKEN\"}"))
                .andExpect(status().isCreated())
                .andReturn();
        String otherProjectId = objectMapper
                .readTree(otherProjRes.getResponse().getContentAsString())
                .get("id")
                .asText();

        String hijackAttempt =
                """
                {
                  "threadId": "%s",
                  "runId": "run-hijack-1",
                  "forwardedProps": {
                    "projectId": "%s"
                  },
                  "messages": [
                    {"id": "m-hijack", "role": "user", "content": "CHECK_PROJECT_INHERITANCE"}
                  ]
                }
                """
                        .formatted(threadId, otherProjectId);
        String hijackSse = executeAguiSsePost("/agui/run/" + empId, otherAuth, hijackAttempt);
        assertTrue(
                hijackSse.contains("\"error\":\"Thread not found:"),
                "Cross-user hijack error should indicate thread not found: " + hijackSse);
        assertTrue(!hijackSse.contains("RUN_STARTED"), "Hijack must be rejected before agent starts: " + hijackSse);
        assertTrue(
                !hijackSse.contains("TEXT_MESSAGE_CONTENT"),
                "Hijack must never produce assistant output: " + hijackSse);
        assertTrue(
                !hijackSse.contains("PROJECT_CTX_OK"), "Hijack must never inherit owner project context: " + hijackSse);

        // Original owner's persisted project binding remains intact after rejected cross-user attempt
        String sseAfterHijack = executeAguiSsePost("/agui/run/" + empId, auth, aguiTurn2);
        assertTrue(
                sseAfterHijack.contains("PROJECT_CTX_OK"), "Owner project binding must stay intact: " + sseAfterHijack);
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
    static class StubBridgeLlmConfig {

        private static final Pattern UPLOAD_PATH_PATTERN =
                Pattern.compile("-\\s+((?:threads/[^\\s]+/)?uploads/metrics\\.txt)");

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
                        String sysPrompt = messages.stream()
                                .filter(m -> m.getRole() == MsgRole.SYSTEM)
                                .map(Msg::getTextContent)
                                .reduce((a, b) -> a + "\n" + b)
                                .orElse("");
                        boolean hasProjectCtx =
                                sysPrompt.contains("<project_context>") && sysPrompt.contains("LAUNCH-Q4-TOKEN");

                        String lastUser = messages.stream()
                                .filter(m -> m.getRole() == MsgRole.USER)
                                .reduce((a, b) -> b)
                                .map(Msg::getTextContent)
                                .orElse("");

                        if ("CHECK_PROJECT_INHERITANCE".equals(lastUser)) {
                            String reply = hasProjectCtx ? "PROJECT_CTX_OK" : "PROJECT_CTX_MISSING";
                            return Flux.just(ChatResponse.builder()
                                    .content(List.of(
                                            TextBlock.builder().text(reply).build()))
                                    .finishReason("stop")
                                    .build());
                        }

                        // Step 1: call read_file on the synced upload path shown in <thread_workspace>
                        List<Msg> toolResults = messages.stream()
                                .filter(m -> m.getRole() == MsgRole.TOOL)
                                .toList();
                        if (toolResults.isEmpty()) {
                            Matcher matcher = UPLOAD_PATH_PATTERN.matcher(sysPrompt);
                            String uploadRelPath = matcher.find() ? matcher.group(1) : "uploads/metrics.txt";
                            return Flux.just(ChatResponse.builder()
                                    .content(List.of(ToolUseBlock.builder()
                                            .id("tc-read-1")
                                            .name("read_file")
                                            .input(Map.of("path", uploadRelPath))
                                            .build()))
                                    .finishReason("tool_calls")
                                    .build());
                        }

                        // Step 2: after read_file, call write_file to create outputs/report.md
                        if (toolResults.size() == 1) {
                            return Flux.just(ChatResponse.builder()
                                    .content(List.of(ToolUseBlock.builder()
                                            .id("tc-write-1")
                                            .name("write_file")
                                            .input(Map.of(
                                                    "path", "outputs/report.md",
                                                    "content", "BRIDGE_ARTIFACT_CONTENT\n"))
                                            .build()))
                                    .finishReason("tool_calls")
                                    .build());
                        }

                        // Step 3: summarize observed project context + read content
                        String firstToolOutput = toolResults.get(0).getContentBlocks(ToolResultBlock.class).stream()
                                .map(b -> b.getOutput() == null
                                        ? ""
                                        : b.getOutput().toString())
                                .reduce("", (a, b) -> a + b);
                        String readStatus = firstToolOutput.contains("revenue=998877")
                                ? "UPLOAD_READ_OK:revenue=998877"
                                : "UPLOAD_READ_FAIL:" + firstToolOutput;
                        String reply = (hasProjectCtx ? "PROJECT_CTX_OK " : "PROJECT_CTX_MISSING ") + readStatus;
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
