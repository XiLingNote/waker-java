package com.waker.server;

import static org.hamcrest.Matchers.containsString;
import static org.hamcrest.Matchers.greaterThanOrEqualTo;
import static org.hamcrest.Matchers.hasSize;
import static org.hamcrest.Matchers.matchesPattern;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.asyncDispatch;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.delete;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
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
import com.waker.server.web.TraceAndAuthFilter;
import io.agentscope.core.message.Msg;
import io.agentscope.core.message.TextBlock;
import io.agentscope.core.model.ChatResponse;
import io.agentscope.core.model.GenerateOptions;
import io.agentscope.core.model.Model;
import io.agentscope.core.model.ToolSchema;
import jakarta.servlet.http.Cookie;
import java.util.List;
import org.junit.jupiter.api.MethodOrderer;
import org.junit.jupiter.api.Order;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.TestMethodOrder;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.actuate.observability.AutoConfigureObservability;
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

@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.MOCK)
@AutoConfigureMockMvc
@AutoConfigureObservability
@ActiveProfiles("test")
@DirtiesContext(classMode = DirtiesContext.ClassMode.AFTER_CLASS)
@TestMethodOrder(MethodOrderer.OrderAnnotation.class)
class AuthAndObservabilityIntegrationTest {

    @Autowired
    private MockMvc mockMvc;

    @Autowired
    private ObjectMapper objectMapper;

    @Test
    @Order(1)
    void traceIdPropagatesAndUnauthorizedReturnsStructuredJsonWithTraceId() throws Exception {
        // Custom X-Trace-Id echoes back in both header and 401 error body
        String customTraceId = "custom-trace-id-001";
        mockMvc.perform(get("/api/auth/me").header(TraceAndAuthFilter.TRACE_HEADER, customTraceId))
                .andExpect(status().isUnauthorized())
                .andExpect(header().string(TraceAndAuthFilter.TRACE_HEADER, customTraceId))
                .andExpect(jsonPath("$.error").value("UNAUTHORIZED"))
                .andExpect(jsonPath("$.retryable").value(false))
                .andExpect(jsonPath("$.trace_id").value(customTraceId));

        // Missing X-Trace-Id generates a 32-char hex trace ID consistent across header and JSON body
        MvcResult autoTraceRes = mockMvc.perform(get("/api/auth/me"))
                .andExpect(status().isUnauthorized())
                .andExpect(header().string(TraceAndAuthFilter.TRACE_HEADER, matchesPattern("^[0-9a-f]{32}$")))
                .andReturn();
        String headerTraceId = autoTraceRes.getResponse().getHeader(TraceAndAuthFilter.TRACE_HEADER);
        assertNotNull(headerTraceId);
        JsonNode errorJson = objectMapper.readTree(autoTraceRes.getResponse().getContentAsString());
        assertEquals(headerTraceId, errorJson.get("trace_id").asText());

        // Unauthenticated AG-UI stream request must also return 401 UNAUTHORIZED
        mockMvc.perform(post("/agui/run")
                        .contentType(MediaType.APPLICATION_JSON)
                        .accept(MediaType.TEXT_EVENT_STREAM)
                        .content("{\"threadId\":\"unauth\",\"runId\":\"unauth\",\"messages\":[]}"))
                .andExpect(status().isUnauthorized())
                .andExpect(jsonPath("$.error").value("UNAUTHORIZED"));
    }

    @Test
    @Order(2)
    void publicModelsFeaturesAndHealthEndpointsWorkWithoutAuth() throws Exception {
        mockMvc.perform(get("/api/models"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.default_model").value("test-model"))
                .andExpect(jsonPath("$.llm_base_url").value("http://127.0.0.1:4000/v1"))
                .andExpect(jsonPath("$.models", hasSize(greaterThanOrEqualTo(6))));

        mockMvc.perform(post("/api/models/resolve")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"model_name\":\"gemini-3.5-flash-lite\",\"thinking_enabled\":true}"))
                .andExpect(status().isUnauthorized());

        mockMvc.perform(get("/api/features"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.auth_enabled").value(true))
                .andExpect(jsonPath("$.allow_registration").value(true))
                .andExpect(jsonPath("$.default_model").value("test-model"))
                .andExpect(jsonPath("$.llm_base_url").value("http://127.0.0.1:4000/v1"))
                .andExpect(jsonPath("$.agui").value(true))
                .andExpect(jsonPath("$.digital_employees").value(true))
                .andExpect(jsonPath("$.proactive_signals").value(true));

        mockMvc.perform(get("/api/health").header(TraceAndAuthFilter.TRACE_HEADER, "health-trace-1"))
                .andExpect(status().isOk())
                .andExpect(header().string(TraceAndAuthFilter.TRACE_HEADER, "health-trace-1"))
                .andExpect(jsonPath("$.status").value("UP"))
                .andExpect(jsonPath("$.service").value("waker-java"))
                .andExpect(jsonPath("$.availableLlmPermits").value(4))
                .andExpect(jsonPath("$.activeLlmCalls").value(0))
                .andExpect(jsonPath("$.defaultModel").value("test-model"))
                .andExpect(jsonPath("$.traceId").value("health-trace-1"));

        mockMvc.perform(get("/api/health/ready"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.status").value("UP"))
                .andExpect(jsonPath("$.ready").value(true))
                .andExpect(jsonPath("$.service").value("waker-java"))
                .andExpect(jsonPath("$.availableLlmPermits").value(4))
                .andExpect(jsonPath("$.activeLlmCalls").value(0))
                .andExpect(jsonPath("$.defaultModel").value("test-model"))
                .andExpect(jsonPath("$.traceId", matchesPattern("^[0-9a-f]{32}$")));
    }

    @Test
    @Order(3)
    void fullAuthLifecyclePatRevocationModelResolveAndThrottleWork() throws Exception {
        // 1. Setup status before initialization
        mockMvc.perform(get("/api/auth/setup-status"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.initialized").value(false))
                .andExpect(jsonPath("$.needs_setup").value(true));

        mockMvc.perform(get("/api/auth/providers"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.providers", hasSize(0)));

        // 2. Initialize primary admin
        MvcResult initRes = mockMvc.perform(post("/api/auth/initialize")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"username\":\"admin\",\"email\":\"admin@local\",\"password\":\"StrongPass123!\"}"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.user.username").value("admin"))
                .andExpect(jsonPath("$.user.role").value("admin"))
                .andReturn();

        String initialToken = objectMapper
                .readTree(initRes.getResponse().getContentAsString())
                .get("access_token")
                .asText();
        Cookie authCookie = initRes.getResponse().getCookie("waker_access_token");
        assertNotNull(authCookie);

        // 3. Duplicate initialize returns 409 Conflict
        mockMvc.perform(post("/api/auth/initialize")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"username\":\"admin2\",\"password\":\"StrongPass123!\"}"))
                .andExpect(status().isConflict())
                .andExpect(jsonPath("$.error").value("CONFLICT"));

        // 4. Access /api/auth/me via Bearer and /api/v1/auth/me via Cookie
        mockMvc.perform(get("/api/auth/me").header(HttpHeaders.AUTHORIZATION, "Bearer " + initialToken))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.username").value("admin"));

        mockMvc.perform(get("/api/v1/auth/me").cookie(authCookie))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.username").value("admin"));

        // 5. Authenticated model resolve & 404 for unknown model
        mockMvc.perform(post("/api/models/resolve")
                        .header(HttpHeaders.AUTHORIZATION, "Bearer " + initialToken)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"model_name\":\"gemini-3.5-flash-lite\",\"thinking_enabled\":true}"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.model_name").value("gemini-3.5-flash-lite"))
                .andExpect(jsonPath("$.thinking_enabled").value(true));

        mockMvc.perform(post("/api/models/resolve")
                        .header(HttpHeaders.AUTHORIZATION, "Bearer " + initialToken)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"model_name\":\"non-existent-model\",\"thinking_enabled\":false}"))
                .andExpect(status().isNotFound())
                .andExpect(jsonPath("$.error").value("NOT_FOUND"));

        // 6. Change password -> bumps token_version -> old JWT invalidated immediately (401)
        MvcResult changeRes = mockMvc.perform(post("/api/auth/change-password")
                        .header(HttpHeaders.AUTHORIZATION, "Bearer " + initialToken)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"current_password\":\"StrongPass123!\",\"new_password\":\"NewStrongPass456!\"}"))
                .andExpect(status().isOk())
                .andReturn();
        String newToken = objectMapper
                .readTree(changeRes.getResponse().getContentAsString())
                .get("access_token")
                .asText();

        mockMvc.perform(get("/api/auth/me").header(HttpHeaders.AUTHORIZATION, "Bearer " + initialToken))
                .andExpect(status().isUnauthorized());

        mockMvc.perform(get("/api/auth/me").header(HttpHeaders.AUTHORIZATION, "Bearer " + newToken))
                .andExpect(status().isOk());

        // 7. Register secondary user and test logout invalidates JWT
        MvcResult registerRes = mockMvc.perform(post("/api/auth/register")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"username\":\"alice\",\"email\":\"alice@local\",\"password\":\"AlicePass123!\"}"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.user.role").value("user"))
                .andReturn();
        String aliceToken = objectMapper
                .readTree(registerRes.getResponse().getContentAsString())
                .get("access_token")
                .asText();

        mockMvc.perform(post("/api/auth/logout").header(HttpHeaders.AUTHORIZATION, "Bearer " + aliceToken))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.status").value("ok"));

        mockMvc.perform(get("/api/auth/me").header(HttpHeaders.AUTHORIZATION, "Bearer " + aliceToken))
                .andExpect(status().isUnauthorized());

        // 8. PAT create -> list -> authenticate -> revoke -> 401
        MvcResult patRes = mockMvc.perform(post("/api/auth/pats")
                        .header(HttpHeaders.AUTHORIZATION, "Bearer " + newToken)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"name\":\"cli-token\",\"scopes\":[\"runs:write\"]}"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.token", containsString("wkp_")))
                .andReturn();
        JsonNode patJson = objectMapper.readTree(patRes.getResponse().getContentAsString());
        String patToken = patJson.get("token").asText();
        String patId = patJson.get("pat").get("id").asText();

        mockMvc.perform(get("/api/auth/pats").header(HttpHeaders.AUTHORIZATION, "Bearer " + newToken))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.items", hasSize(1)))
                .andExpect(jsonPath("$.items[0].id").value(patId));

        mockMvc.perform(get("/api/auth/me").header(HttpHeaders.AUTHORIZATION, "Bearer " + patToken))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.username").value("admin"));

        mockMvc.perform(delete("/api/auth/pats/" + patId).header(HttpHeaders.AUTHORIZATION, "Bearer " + newToken))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.status").value("revoked"));

        mockMvc.perform(get("/api/auth/me").header(HttpHeaders.AUTHORIZATION, "Bearer " + patToken))
                .andExpect(status().isUnauthorized());

        // 9. Brute-force throttle: 3 wrong passwords -> 4th attempt returns 429
        for (int i = 0; i < 3; i++) {
            mockMvc.perform(post("/api/auth/login/local")
                            .contentType(MediaType.APPLICATION_JSON)
                            .content("{\"username\":\"admin\",\"password\":\"wrong-pass\"}"))
                    .andExpect(status().isUnauthorized());
        }
        mockMvc.perform(post("/api/auth/login/local")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"username\":\"admin\",\"password\":\"wrong-pass\"}"))
                .andExpect(status().isTooManyRequests())
                .andExpect(jsonPath("$.error").value("RATE_LIMITED"));

        // Alice can still login cleanly
        mockMvc.perform(post("/api/auth/login/local")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"username\":\"alice\",\"password\":\"AlicePass123!\"}"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.user.username").value("alice"));
    }

    @Test
    @Order(4)
    void prometheusEndpointExposesWakerLlmMetricsAfterAguiRun() throws Exception {
        MvcResult loginRes = mockMvc.perform(post("/api/auth/login/local")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"username\":\"alice\",\"password\":\"AlicePass123!\"}"))
                .andReturn();
        String authHeader;
        if (loginRes.getResponse().getStatus() == 200) {
            authHeader = "Bearer "
                    + objectMapper
                            .readTree(loginRes.getResponse().getContentAsString())
                            .get("access_token")
                            .asText();
        } else {
            MvcResult regRes = mockMvc.perform(post("/api/auth/register")
                            .contentType(MediaType.APPLICATION_JSON)
                            .content("{\"username\":\"prom_user\",\"password\":\"PromPass123!\"}"))
                    .andExpect(status().isCreated())
                    .andReturn();
            authHeader = "Bearer "
                    + objectMapper
                            .readTree(regRes.getResponse().getContentAsString())
                            .get("access_token")
                            .asText();
        }

        String payload =
                """
                {
                  "threadId": "thread-prom-1",
                  "runId": "run-prom-1",
                  "messages": [
                    {"id": "m1", "role": "user", "content": "ping metrics"}
                  ]
                }
                """;
        MvcResult started = mockMvc.perform(post("/agui/run")
                        .header(HttpHeaders.AUTHORIZATION, authHeader)
                        .header(TraceAndAuthFilter.TRACE_HEADER, "prom-trace-1")
                        .contentType(MediaType.APPLICATION_JSON)
                        .accept(MediaType.TEXT_EVENT_STREAM)
                        .content(payload))
                .andExpect(request().asyncStarted())
                .andExpect(header().string(TraceAndAuthFilter.TRACE_HEADER, "prom-trace-1"))
                .andReturn();
        started.getAsyncResult(10_000L);

        MvcResult completed = mockMvc.perform(asyncDispatch(started))
                .andExpect(status().isOk())
                .andExpect(content().contentTypeCompatibleWith(MediaType.TEXT_EVENT_STREAM))
                .andReturn();
        assertTrue(completed.getResponse().getContentAsString().contains("RUN_FINISHED"));

        // Anonymous access to sensitive actuator metrics/prometheus endpoints must be rejected with 401
        mockMvc.perform(get("/actuator/prometheus")).andExpect(status().isUnauthorized());

        // Non-admin user must receive 403 Forbidden on actuator metrics and global employee/skills mutations
        mockMvc.perform(get("/actuator/prometheus").header(HttpHeaders.AUTHORIZATION, authHeader))
                .andExpect(status().isForbidden());
        mockMvc.perform(post("/api/skills/reload").header(HttpHeaders.AUTHORIZATION, authHeader))
                .andExpect(status().isForbidden());
        mockMvc.perform(post("/api/employees")
                        .header(HttpHeaders.AUTHORIZATION, authHeader)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"id\":\"unauth-emp\",\"name\":\"Unauth\"}"))
                .andExpect(status().isForbidden());

        // Admin user can scrape /actuator/prometheus cleanly
        MvcResult adminLoginRes = mockMvc.perform(post("/api/auth/login/local")
                        .header("X-Forwarded-For", "198.51.100.77")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"username\":\"admin\",\"password\":\"NewStrongPass456!\"}"))
                .andExpect(status().isOk())
                .andReturn();
        String adminAuthHeader = "Bearer "
                + objectMapper
                        .readTree(adminLoginRes.getResponse().getContentAsString())
                        .get("access_token")
                        .asText();

        MvcResult promRes = mockMvc.perform(
                        get("/actuator/prometheus").header(HttpHeaders.AUTHORIZATION, adminAuthHeader))
                .andExpect(status().isOk())
                .andReturn();
        String metricsText = promRes.getResponse().getContentAsString();
        assertTrue(metricsText.contains("waker_llm_calls_active"), "Missing active gauge:\n" + metricsText);
        assertTrue(
                metricsText.contains("waker_llm_calls_available_permits"),
                "Missing available permits gauge:\n" + metricsText);
        assertTrue(metricsText.contains("waker_llm_calls_total"), "Missing total calls counter:\n" + metricsText);
        assertTrue(
                metricsText.contains("waker_llm_calls_duration_seconds"),
                "Missing call duration timer:\n" + metricsText);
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
