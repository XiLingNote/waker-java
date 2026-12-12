package com.waker.server.employee;

import static org.hamcrest.Matchers.containsString;
import static org.hamcrest.Matchers.greaterThanOrEqualTo;
import static org.hamcrest.Matchers.hasSize;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotSame;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.asyncDispatch;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.delete;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.patch;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.put;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.content;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.request;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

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
import io.agentscope.harness.agent.HarnessAgent;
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
            "waker.workspace.data-dir=${java.io.tmpdir}/waker-emp-ws-${random.uuid}",
            "waker.runtime.workspace-root=${java.io.tmpdir}/waker-emp-rt-${random.uuid}",
            "waker.runtime.skills.shared-root=${java.io.tmpdir}/waker-emp-skills-${random.uuid}"
        })
@AutoConfigureMockMvc
@ActiveProfiles("test")
@DirtiesContext(classMode = DirtiesContext.ClassMode.AFTER_CLASS)
class DigitalEmployeeControllerIntegrationTest {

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
                        String sys = messages.stream()
                                .filter(m -> m.getRole() == MsgRole.SYSTEM)
                                .map(Msg::getTextContent)
                                .findFirst()
                                .orElse("");
                        return Flux.just(ChatResponse.builder()
                                .content(List.of(TextBlock.builder()
                                        .text("[model=" + resolved + "] " + sys)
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
    private DigitalEmployeeAgentFactory agentFactory;

    @Autowired
    private AguiAgentRegistry aguiAgentRegistry;

    @Test
    void fullDigitalEmployeeLifecycleSynchronizesAgentCacheAndAguiRegistry() throws Exception {
        MvcResult initRes = mockMvc.perform(post("/api/auth/initialize")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"username\":\"admin\",\"email\":\"admin@local\",\"password\":\"AdminStrong1!\"}"))
                .andExpect(status().isOk())
                .andReturn();
        String auth = "Bearer "
                + objectMapper
                        .readTree(initRes.getResponse().getContentAsString())
                        .get("access_token")
                        .asText();

        // 1. List initial built-in employees & filter validation
        mockMvc.perform(get("/api/employees").header(HttpHeaders.AUTHORIZATION, auth))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.total", greaterThanOrEqualTo(3)));

        mockMvc.perform(get("/api/employees").param("enabled", "true").header(HttpHeaders.AUTHORIZATION, auth))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.total", greaterThanOrEqualTo(3)));

        mockMvc.perform(get("/api/employees").param("status", "unknown-state").header(HttpHeaders.AUTHORIZATION, auth))
                .andExpect(status().isBadRequest());

        // 2. Validation failures: bad ID (400), path traversal workspace_dir (400), duplicate ID (409)
        mockMvc.perform(post("/api/employees")
                        .header(HttpHeaders.AUTHORIZATION, auth)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"employee_id\":\"bad id!\",\"name\":\"Bad\"}"))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.error").value("INVALID_ARGUMENT"));

        mockMvc.perform(post("/api/employees")
                        .header(HttpHeaders.AUTHORIZATION, auth)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"id\":\"escape-emp\",\"name\":\"Escape\",\"workspace_dir\":\"../../etc/passwd\"}"))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.error").value("PATH_TRAVERSAL_DENIED"));

        mockMvc.perform(post("/api/employees")
                        .header(HttpHeaders.AUTHORIZATION, auth)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"employee_id\":\"general-assistant\",\"name\":\"Dup\"}"))
                .andExpect(status().isConflict())
                .andExpect(jsonPath("$.error").value("CONFLICT"));

        // 3. Create custom employee -> 201 Created -> immediately registered in AguiAgentRegistry
        String customId = "finance-auditor";
        assertFalse(aguiAgentRegistry.hasAgent(customId));
        mockMvc.perform(
                        post("/api/employees")
                                .header(HttpHeaders.AUTHORIZATION, auth)
                                .contentType(MediaType.APPLICATION_JSON)
                                .content(
                                        """
                                {
                                  "id": "finance-auditor",
                                  "employee_no": "WK-0099",
                                  "name": "Finance Auditor",
                                  "role": "Compliance Reviewer",
                                  "department": "Finance",
                                  "system_prompt": "Audit invoices strictly.",
                                  "model": "gemini-3.5-flash-lite",
                                  "skills": ["sql-audit"],
                                  "allowed_tools": ["filesystem"],
                                  "workspace_dir": "custom/finance",
                                  "max_steps": 10,
                                  "enabled": true
                                }
                                """))
                .andExpect(status().isCreated())
                .andExpect(jsonPath("$.employee_id").value(customId))
                .andExpect(jsonPath("$.employee_no").value("WK-0099"))
                .andExpect(jsonPath("$.department").value("Finance"))
                .andExpect(jsonPath("$.enabled").value(true))
                .andExpect(jsonPath("$.status").value("active"))
                .andExpect(jsonPath("$.agui_endpoint").value("/agui/run/" + customId));

        assertTrue(aguiAgentRegistry.hasAgent(customId), "Created employee must be registered in AG-UI immediately");

        // 4. Verify live AG-UI SSE endpoint routes to the newly created employee
        String aguiPayload =
                """
                {
                  "threadId": "thread-emp-1",
                  "runId": "run-emp-1",
                  "messages": [
                    {"id": "m1", "role": "user", "content": "check ledger"}
                  ]
                }
                """;
        MvcResult started = mockMvc.perform(post("/agui/run/" + customId)
                        .header(HttpHeaders.AUTHORIZATION, auth)
                        .contentType(MediaType.APPLICATION_JSON)
                        .accept(MediaType.TEXT_EVENT_STREAM)
                        .content(aguiPayload))
                .andExpect(request().asyncStarted())
                .andReturn();
        started.getAsyncResult(10_000L);
        MvcResult completed = mockMvc.perform(asyncDispatch(started))
                .andExpect(status().isOk())
                .andExpect(content().contentTypeCompatibleWith(MediaType.TEXT_EVENT_STREAM))
                .andReturn();
        String sseBody = completed.getResponse().getContentAsString();
        assertTrue(sseBody.contains("Finance Auditor"), "Expected custom employee persona in SSE: " + sseBody);
        assertTrue(sseBody.contains("RUN_FINISHED"));

        // Confirm agent is cached in factory
        HarnessAgent cachedBeforePolicy = agentFactory.getOrCreateAgent(customId);
        assertSame(cachedBeforePolicy, agentFactory.getOrCreateAgent(customId));
        int countBeforeEvict = agentFactory.cachedAgentCount();

        // 5. GET + PATCH + PUT + PUT /policy -> triggers evictAgent() and updates model/skills/tools
        mockMvc.perform(get("/api/employees/" + customId).header(HttpHeaders.AUTHORIZATION, auth))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.name").value("Finance Auditor"));

        mockMvc.perform(patch("/api/employees/" + customId)
                        .header(HttpHeaders.AUTHORIZATION, auth)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"role\":\"Senior Compliance Auditor\",\"model\":\"\",\"max_steps\":16}"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.role").value("Senior Compliance Auditor"))
                .andExpect(jsonPath("$.model").doesNotExist())
                .andExpect(jsonPath("$.max_steps").value(16));

        // Patch already evicted cached agent immediately
        assertEquals(countBeforeEvict - 1, agentFactory.cachedAgentCount());
        HarnessAgent rebuiltAfterPatch = agentFactory.getOrCreateAgent(customId);
        assertNotSame(cachedBeforePolicy, rebuiltAfterPatch);

        mockMvc.perform(
                        put("/api/employees/" + customId + "/policy")
                                .header(HttpHeaders.AUTHORIZATION, auth)
                                .contentType(MediaType.APPLICATION_JSON)
                                .content(
                                        """
                                {
                                  "model": "gemini-3.8-flash",
                                  "skills": ["reporting", "risk-check"],
                                  "allowed_tools": ["filesystem", "web"],
                                  "interrupt_on": ["web"],
                                  "max_steps": 18
                                }
                                """))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.model").value("gemini-3.8-flash"))
                .andExpect(jsonPath("$.skills", hasSize(2)))
                .andExpect(jsonPath("$.allowed_tools", hasSize(2)))
                .andExpect(jsonPath("$.interrupt_on[0]").value("web"))
                .andExpect(jsonPath("$.max_steps").value(18));

        HarnessAgent rebuiltAfterPolicy = agentFactory.getOrCreateAgent(customId);
        assertNotSame(rebuiltAfterPatch, rebuiltAfterPolicy);
        assertEquals("gemini-3.8-flash", rebuiltAfterPolicy.getModel().getModelName());

        // 6. Disable -> unregistered from AG-UI & evicted from cache; Enable -> re-registered in AG-UI
        mockMvc.perform(post("/api/employees/" + customId + "/disable").header(HttpHeaders.AUTHORIZATION, auth))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.enabled").value(false))
                .andExpect(jsonPath("$.status").value("disabled"));
        assertFalse(aguiAgentRegistry.hasAgent(customId), "Disabled employee must be unregistered from AG-UI");

        mockMvc.perform(get("/api/employees").param("status", "disabled").header(HttpHeaders.AUTHORIZATION, auth))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.employees[0].employee_id").value(customId));

        mockMvc.perform(post("/api/employees/" + customId + "/enable").header(HttpHeaders.AUTHORIZATION, auth))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.enabled").value(true))
                .andExpect(jsonPath("$.status").value("active"));
        assertTrue(aguiAgentRegistry.hasAgent(customId), "Re-enabled employee must be registered in AG-UI");

        // 7. Protect default employee from deletion (409 Conflict)
        mockMvc.perform(delete("/api/employees/general-assistant").header(HttpHeaders.AUTHORIZATION, auth))
                .andExpect(status().isConflict())
                .andExpect(jsonPath("$.error", containsString("CONFLICT")));
        assertTrue(aguiAgentRegistry.hasAgent("general-assistant"));

        // 8. Delete custom employee -> unregistered from AG-UI and 404 on subsequent GET
        mockMvc.perform(delete("/api/employees/" + customId).header(HttpHeaders.AUTHORIZATION, auth))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.deleted").value(true))
                .andExpect(jsonPath("$.status").value("deleted"));
        assertFalse(aguiAgentRegistry.hasAgent(customId), "Deleted employee must be removed from AG-UI");

        mockMvc.perform(get("/api/employees/" + customId).header(HttpHeaders.AUTHORIZATION, auth))
                .andExpect(status().isNotFound());
    }
}
