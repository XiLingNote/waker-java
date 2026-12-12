package com.waker.server;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.asyncDispatch;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.content;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.request;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.waker.common.limiter.PriorityLlmLimiter;
import com.waker.runtime.agent.DigitalEmployeeAgentFactory;
import com.waker.runtime.config.WakerRuntimeProperties;
import com.waker.runtime.llm.LlmMetricsRecorder;
import com.waker.runtime.llm.PriorityGuardedModel;
import com.waker.runtime.llm.WakerLlmModelFactory;
import io.agentscope.core.agui.registry.AguiAgentRegistry;
import io.agentscope.core.message.Msg;
import io.agentscope.core.message.MsgRole;
import io.agentscope.core.message.TextBlock;
import io.agentscope.core.model.ChatResponse;
import io.agentscope.core.model.GenerateOptions;
import io.agentscope.core.model.Model;
import io.agentscope.core.model.ToolSchema;
import io.agentscope.spring.boot.agui.mvc.AguiRestController;
import io.micrometer.core.instrument.Counter;
import io.micrometer.core.instrument.MeterRegistry;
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
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.MvcResult;
import reactor.core.publisher.Flux;

@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.MOCK)
@AutoConfigureMockMvc
@ActiveProfiles("test")
class WakerServerAguiIntegrationTest {

    @Autowired
    private MockMvc mockMvc;

    @Autowired
    private AguiRestController aguiRestController;

    @Autowired
    private AguiAgentRegistry aguiAgentRegistry;

    @Autowired
    private DigitalEmployeeAgentFactory agentFactory;

    @Autowired
    private PriorityLlmLimiter priorityLlmLimiter;

    @Autowired
    private WakerRuntimeProperties runtimeProperties;

    @Autowired
    private MeterRegistry meterRegistry;

    @Autowired
    private ObjectMapper objectMapper;

    private String cachedAuthHeader;

    private String ensureAuthHeader() throws Exception {
        if (cachedAuthHeader != null) {
            return cachedAuthHeader;
        }
        MvcResult init = mockMvc.perform(post("/api/auth/initialize")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"username\":\"agui_tester\",\"password\":\"AguiPass123!\"}"))
                .andReturn();
        int initStatus = init.getResponse().getStatus();
        if (initStatus == 200 || initStatus == 201) {
            JsonNode json = objectMapper.readTree(init.getResponse().getContentAsString());
            cachedAuthHeader = "Bearer " + json.get("access_token").asText();
            return cachedAuthHeader;
        }
        MvcResult reg = mockMvc.perform(post("/api/auth/register")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"username\":\"agui_tester\",\"password\":\"AguiPass123!\"}"))
                .andReturn();
        int regStatus = reg.getResponse().getStatus();
        if (regStatus == 200 || regStatus == 201) {
            JsonNode json = objectMapper.readTree(reg.getResponse().getContentAsString());
            cachedAuthHeader = "Bearer " + json.get("access_token").asText();
            return cachedAuthHeader;
        }
        MvcResult login = mockMvc.perform(post("/api/auth/login/local")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"username\":\"agui_tester\",\"password\":\"AguiPass123!\"}"))
                .andExpect(status().isOk())
                .andReturn();
        JsonNode json = objectMapper.readTree(login.getResponse().getContentAsString());
        cachedAuthHeader = "Bearer " + json.get("access_token").asText();
        return cachedAuthHeader;
    }

    @Test
    void healthEndpointAndRuntimeAutoConfigurationAreWired() throws Exception {
        assertNotNull(aguiRestController);
        assertNotNull(agentFactory);
        assertTrue(aguiAgentRegistry.hasAgent("general-assistant"));
        assertTrue(aguiAgentRegistry.hasAgent("research-analyst"));
        assertTrue(aguiAgentRegistry.hasAgent("ops-oncall"));
        assertEquals("http://127.0.0.1:4000/v1", runtimeProperties.llm().baseUrl());
        assertEquals("test-model", runtimeProperties.defaultModel());

        mockMvc.perform(get("/api/health"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.status").value("UP"))
                .andExpect(jsonPath("$.service").value("waker-java"))
                .andExpect(jsonPath("$.availableLlmPermits").value(4));
    }

    @Test
    void streamsDefaultDigitalEmployeeResponseOverAguiEndpoint() throws Exception {
        String payload =
                """
                {
                  "threadId": "thread-default-1",
                  "runId": "run-default-1",
                  "messages": [
                    {"id": "m1", "role": "user", "content": "hello waker"}
                  ]
                }
                """;

        String sseBody = executeAguiSsePost("/agui/run", null, payload);

        assertTrue(sseBody.contains("RUN_STARTED"), "Expected RUN_STARTED in SSE stream: " + sseBody);
        assertTrue(sseBody.contains("TEXT_MESSAGE_CONTENT"), "Expected TEXT_MESSAGE_CONTENT in SSE stream: " + sseBody);
        assertTrue(sseBody.contains("General Assistant"), "Expected general-assistant persona reply: " + sseBody);
        assertTrue(sseBody.contains("hello waker"), "Expected echoed user text: " + sseBody);
        assertTrue(sseBody.contains("RUN_FINISHED"), "Expected RUN_FINISHED in SSE stream: " + sseBody);
        assertEquals(4, priorityLlmLimiter.availablePermits());

        Counter totalCounter = meterRegistry
                .find(LlmMetricsRecorder.METRIC_TOTAL_CALLS)
                .tag("outcome", "success")
                .counter();
        assertNotNull(totalCounter);
        assertTrue(totalCounter.count() >= 1.0);
    }

    @Test
    void routesToSpecifiedDigitalEmployeeByPathAndMaintainsSessionMemoryByHeader() throws Exception {
        String researchPayload =
                """
                {
                  "threadId": "thread-research-1",
                  "runId": "run-research-1",
                  "messages": [
                    {"id": "m1", "role": "user", "content": "analyze market"}
                  ]
                }
                """;

        String researchSse = executeAguiSsePost("/agui/run/research-analyst", null, researchPayload);
        assertTrue(researchSse.contains("Research Analyst"), "Expected Research Analyst reply: " + researchSse);
        assertTrue(researchSse.contains("RUN_FINISHED"), "Expected RUN_FINISHED: " + researchSse);

        // Multi-turn conversation with ops-oncall on the same threadId via X-Agent-Id header
        String opsTurn1 =
                """
                {
                  "threadId": "thread-ops-memory",
                  "runId": "run-ops-1",
                  "messages": [
                    {"id": "o1", "role": "user", "content": "alert cpu high"}
                  ]
                }
                """;
        String opsSse1 = executeAguiSsePost("/agui/run", "ops-oncall", opsTurn1);
        assertTrue(opsSse1.contains("Ops On-Call"), "Expected Ops On-Call reply: " + opsSse1);
        assertTrue(opsSse1.contains("userTurns=1"), "Expected turn 1 count: " + opsSse1);

        String opsTurn2 =
                """
                {
                  "threadId": "thread-ops-memory",
                  "runId": "run-ops-2",
                  "messages": [
                    {"id": "o2", "role": "user", "content": "check pod logs"}
                  ]
                }
                """;
        String opsSse2 = executeAguiSsePost("/agui/run", "ops-oncall", opsTurn2);
        assertTrue(opsSse2.contains("Ops On-Call"), "Expected Ops On-Call reply on turn 2: " + opsSse2);
        assertTrue(opsSse2.contains("userTurns=2"), "Expected server-side session memory on turn 2: " + opsSse2);
        assertEquals(4, priorityLlmLimiter.availablePermits());
    }

    @Test
    void rejectsUnauthenticatedAguiRequestsWith401() throws Exception {
        String payload =
                """
                {
                  "threadId": "thread-unauth-1",
                  "runId": "run-unauth-1",
                  "messages": [
                    {"id": "m1", "role": "user", "content": "unauthorized attempt"}
                  ]
                }
                """;
        mockMvc.perform(post("/agui/run")
                        .contentType(MediaType.APPLICATION_JSON)
                        .accept(MediaType.TEXT_EVENT_STREAM)
                        .content(payload))
                .andExpect(status().isUnauthorized())
                .andExpect(jsonPath("$.error").value("UNAUTHORIZED"));

        mockMvc.perform(post("/agui/run/ops-oncall")
                        .contentType(MediaType.APPLICATION_JSON)
                        .accept(MediaType.TEXT_EVENT_STREAM)
                        .content(payload))
                .andExpect(status().isUnauthorized())
                .andExpect(jsonPath("$.error").value("UNAUTHORIZED"));
    }

    @Test
    void handlesInvalidAguiJsonGracefully() throws Exception {
        mockMvc.perform(post("/agui/run")
                        .header(HttpHeaders.AUTHORIZATION, ensureAuthHeader())
                        .contentType(MediaType.APPLICATION_JSON)
                        .accept(MediaType.TEXT_EVENT_STREAM)
                        .content("{invalid-json"))
                .andExpect(status().isBadRequest())
                .andExpect(content().string(org.hamcrest.Matchers.containsString("Failed to parse request")));
    }

    private String executeAguiSsePost(String path, String agentIdHeader, String body) throws Exception {
        var req = post(path)
                .header(HttpHeaders.AUTHORIZATION, ensureAuthHeader())
                .contentType(MediaType.APPLICATION_JSON)
                .accept(MediaType.TEXT_EVENT_STREAM)
                .content(body);
        if (agentIdHeader != null) {
            req.header("X-Agent-Id", agentIdHeader);
        }

        MvcResult started =
                mockMvc.perform(req).andExpect(request().asyncStarted()).andReturn();
        started.getAsyncResult(10_000L);

        MvcResult completed = mockMvc.perform(asyncDispatch(started))
                .andExpect(status().isOk())
                .andExpect(content().contentTypeCompatibleWith(MediaType.TEXT_EVENT_STREAM))
                .andReturn();
        return completed.getResponse().getContentAsString();
    }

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
                        String persona = messages.stream()
                                .filter(m -> m.getRole() == MsgRole.SYSTEM)
                                .map(Msg::getTextContent)
                                .findFirst()
                                .orElse("unknown");
                        String personaTag = extractPersonaTag(persona);
                        long userTurns = messages.stream()
                                .filter(m -> m.getRole() == MsgRole.USER)
                                .count();
                        String lastUser = messages.stream()
                                .filter(m -> m.getRole() == MsgRole.USER)
                                .reduce((first, second) -> second)
                                .map(Msg::getTextContent)
                                .orElse("");
                        return Flux.just(
                                ChatResponse.builder()
                                        .content(List.of(TextBlock.builder()
                                                .text("[" + personaTag + "] ")
                                                .build()))
                                        .build(),
                                ChatResponse.builder()
                                        .content(List.of(TextBlock.builder()
                                                .text("userTurns=" + userTurns + " echo=" + lastUser)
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

        private static String extractPersonaTag(String sysPrompt) {
            if (sysPrompt.contains("Research Analyst")) {
                return "Research Analyst";
            }
            if (sysPrompt.contains("Ops On-Call")) {
                return "Ops On-Call";
            }
            if (sysPrompt.contains("General Assistant")) {
                return "General Assistant";
            }
            return "Digital Employee";
        }
    }
}
