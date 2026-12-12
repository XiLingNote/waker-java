package com.waker.server;

import static org.hamcrest.Matchers.containsString;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertNotNull;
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

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.waker.common.limiter.PriorityLlmLimiter;
import com.waker.runtime.config.WakerRuntimeProperties;
import com.waker.runtime.employee.DigitalEmployeeRegistry;
import com.waker.runtime.employee.PersistentDigitalEmployeeRegistry;
import com.waker.runtime.llm.LlmMetricsRecorder;
import com.waker.runtime.llm.PriorityGuardedModel;
import com.waker.runtime.llm.WakerLlmModelFactory;
import com.waker.storage.approval.JdbcToolApprovalRepository;
import com.waker.storage.approval.ToolApprovalRepository;
import com.waker.storage.employee.DigitalEmployeeRepository;
import com.waker.storage.employee.JdbcDigitalEmployeeRepository;
import com.waker.storage.memory.JdbcMemoryRepository;
import com.waker.storage.memory.MemoryRepository;
import com.waker.storage.project.JdbcProjectDocumentRepository;
import com.waker.storage.project.JdbcProjectRepository;
import com.waker.storage.project.ProjectDocumentRepository;
import com.waker.storage.project.ProjectRepository;
import com.waker.storage.signal.JdbcProactiveDigestRepository;
import com.waker.storage.signal.JdbcSignalEventRepository;
import com.waker.storage.signal.JdbcSignalSourceRepository;
import com.waker.storage.signal.ProactiveDigestRepository;
import com.waker.storage.signal.SignalEventRepository;
import com.waker.storage.signal.SignalSourceRepository;
import com.waker.storage.thread.JdbcThreadMetaRepository;
import com.waker.storage.thread.ThreadMetaRepository;
import com.waker.storage.user.JdbcPatRepository;
import com.waker.storage.user.JdbcUserRepository;
import com.waker.storage.user.PatRepository;
import com.waker.storage.user.UserRepository;
import io.agentscope.core.agui.registry.AguiAgentRegistry;
import io.agentscope.core.message.Msg;
import io.agentscope.core.message.MsgRole;
import io.agentscope.core.message.TextBlock;
import io.agentscope.core.model.ChatResponse;
import io.agentscope.core.model.GenerateOptions;
import io.agentscope.core.model.Model;
import io.agentscope.core.model.ToolSchema;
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
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.annotation.DirtiesContext;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.MvcResult;
import reactor.core.publisher.Flux;

/**
 * End-to-end integration test running with real H2 (PostgreSQL mode) DataSource and Flyway migrations,
 * verifying automatic JDBC repository wiring, seeded {@link PersistentDigitalEmployeeRegistry},
 * user initialization + PAT authentication, and AG-UI streaming dialogue.
 */
@SpringBootTest(
        webEnvironment = SpringBootTest.WebEnvironment.MOCK,
        properties = {
            "spring.datasource.url=jdbc:h2:mem:waker_server_jdbc_it;MODE=PostgreSQL;DATABASE_TO_LOWER=TRUE;DB_CLOSE_DELAY=-1",
            "spring.datasource.driver-class-name=org.h2.Driver",
            "spring.datasource.username=sa",
            "spring.datasource.password=",
            "spring.flyway.enabled=true",
            "spring.autoconfigure.exclude=org.springframework.boot.autoconfigure.data.redis.RedisAutoConfiguration,"
                    + "org.springframework.boot.autoconfigure.data.redis.RedisRepositoriesAutoConfiguration",
            "waker.auth.enabled=true",
            "waker.auth.jwt-secret=jdbc-integration-test-secret-key-32bytes-min",
            "waker.auth.allow-registration=false",
            "waker.runtime.workspace-root=${java.io.tmpdir}/waker-jdbc-it-workspace",
            "waker.runtime.default-model=jdbc-test-model",
            "waker.runtime.state-store.type=memory",
            "waker.runtime.studio.enabled=false"
        })
@AutoConfigureMockMvc
@DirtiesContext(classMode = DirtiesContext.ClassMode.AFTER_CLASS)
class JdbcFlywayPersistenceIntegrationTest {

    @Autowired
    private MockMvc mockMvc;

    @Autowired
    private ObjectMapper objectMapper;

    @Autowired
    private JdbcTemplate jdbcTemplate;

    @Autowired
    private UserRepository userRepository;

    @Autowired
    private PatRepository patRepository;

    @Autowired
    private DigitalEmployeeRepository digitalEmployeeRepository;

    @Autowired
    private DigitalEmployeeRegistry digitalEmployeeRegistry;

    @Autowired
    private SignalSourceRepository signalSourceRepository;

    @Autowired
    private SignalEventRepository signalEventRepository;

    @Autowired
    private ProactiveDigestRepository proactiveDigestRepository;

    @Autowired
    private ProjectRepository projectRepository;

    @Autowired
    private ProjectDocumentRepository projectDocumentRepository;

    @Autowired
    private MemoryRepository memoryRepository;

    @Autowired
    private ThreadMetaRepository threadMetaRepository;

    @Autowired
    private ToolApprovalRepository toolApprovalRepository;

    @Autowired
    private AguiAgentRegistry aguiAgentRegistry;

    @Test
    void wiresAllJdbcRepositoriesMigratesFlywaySeedsEmployeesAndRunsAuthAndAguiFlow() throws Exception {
        // 1. Verify JDBC auto-configuration took precedence over in-memory fallbacks
        assertInstanceOf(JdbcUserRepository.class, userRepository);
        assertInstanceOf(JdbcPatRepository.class, patRepository);
        assertInstanceOf(JdbcDigitalEmployeeRepository.class, digitalEmployeeRepository);
        assertInstanceOf(PersistentDigitalEmployeeRegistry.class, digitalEmployeeRegistry);
        assertInstanceOf(JdbcSignalSourceRepository.class, signalSourceRepository);
        assertInstanceOf(JdbcSignalEventRepository.class, signalEventRepository);
        assertInstanceOf(JdbcProactiveDigestRepository.class, proactiveDigestRepository);
        assertInstanceOf(JdbcProjectRepository.class, projectRepository);
        assertInstanceOf(JdbcProjectDocumentRepository.class, projectDocumentRepository);
        assertInstanceOf(JdbcMemoryRepository.class, memoryRepository);
        assertInstanceOf(JdbcThreadMetaRepository.class, threadMetaRepository);
        assertInstanceOf(JdbcToolApprovalRepository.class, toolApprovalRepository);

        // 2. Verify Flyway ran and default digital employees were seeded into PostgreSQL-compatible DB
        Integer employeeCount = jdbcTemplate.queryForObject("SELECT COUNT(*) FROM digital_employees", Integer.class);
        assertEquals(3, employeeCount);
        assertTrue(aguiAgentRegistry.hasAgent("general-assistant"));
        assertTrue(aguiAgentRegistry.hasAgent("research-analyst"));
        assertTrue(aguiAgentRegistry.hasAgent("ops-oncall"));

        // 3. Initialize admin user -> persisted into users table
        MvcResult initRes = mockMvc.perform(
                        post("/api/auth/initialize")
                                .contentType(MediaType.APPLICATION_JSON)
                                .content(
                                        "{\"username\":\"jdbcadmin\",\"email\":\"jdbc@local\",\"password\":\"StrongJdbc123!\"}"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.user.username").value("jdbcadmin"))
                .andExpect(jsonPath("$.user.role").value("admin"))
                .andReturn();
        String jwtToken = objectMapper
                .readTree(initRes.getResponse().getContentAsString())
                .get("access_token")
                .asText();
        assertEquals(1, jdbcTemplate.queryForObject("SELECT COUNT(*) FROM users", Integer.class));

        // 4. Create PAT -> persisted into pats table -> authenticate via PAT
        MvcResult patRes = mockMvc.perform(post("/api/auth/pats")
                        .header(HttpHeaders.AUTHORIZATION, "Bearer " + jwtToken)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"name\":\"jdbc-pat\",\"scopes\":[\"runs:write\"]}"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.token", containsString("wkp_")))
                .andReturn();
        JsonNode patJson = objectMapper.readTree(patRes.getResponse().getContentAsString());
        String patToken = patJson.get("token").asText();
        assertEquals(1, jdbcTemplate.queryForObject("SELECT COUNT(*) FROM pats", Integer.class));

        mockMvc.perform(get("/api/auth/me").header(HttpHeaders.AUTHORIZATION, "Bearer " + patToken))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.username").value("jdbcadmin"));
        assertNotNull(patRepository
                .listByUser(
                        userRepository.findByUsername("jdbcadmin").orElseThrow().id())
                .get(0)
                .lastUsedAt());

        // 5. Execute AG-UI streaming dialogue against DB-backed digital employee
        String aguiPayload =
                """
                {
                  "threadId": "thread-jdbc-1",
                  "runId": "run-jdbc-1",
                  "messages": [
                    {"id": "m1", "role": "user", "content": "check jdbc persistence"}
                  ]
                }
                """;
        MvcResult started = mockMvc.perform(post("/agui/run/ops-oncall")
                        .header(HttpHeaders.AUTHORIZATION, "Bearer " + patToken)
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
        String sseBody = completed.getResponse().getContentAsString(java.nio.charset.StandardCharsets.UTF_8);
        assertTrue(sseBody.contains("RUN_STARTED"), "Expected RUN_STARTED in SSE: " + sseBody);
        assertTrue(sseBody.contains("TEXT_MESSAGE_CONTENT"), "Expected TEXT_MESSAGE_CONTENT in SSE: " + sseBody);
        assertTrue(sseBody.contains("运维值守专员"), "Expected DB-backed Ops On-Call persona: " + sseBody);
        assertTrue(sseBody.contains("RUN_FINISHED"), "Expected RUN_FINISHED in SSE: " + sseBody);

        // 6. Verify /api/threads JDBC persistence (upsert, list, filter, rename, delete)
        mockMvc.perform(
                        put("/api/threads/thr-jdbc-sync")
                                .header(HttpHeaders.AUTHORIZATION, "Bearer " + jwtToken)
                                .contentType(MediaType.APPLICATION_JSON)
                                .content(
                                        "{\"title\":\"JDBC Sync Thread\",\"employee_id\":\"research-analyst\",\"last_message_preview\":\"Cross-device sync check\"}"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.thread_id").value("thr-jdbc-sync"))
                .andExpect(jsonPath("$.title").value("JDBC Sync Thread"))
                .andExpect(jsonPath("$.employee_id").value("research-analyst"))
                .andExpect(jsonPath("$.last_message_preview").value("Cross-device sync check"));

        mockMvc.perform(get("/api/threads")
                        .param("q", "cross-device")
                        .header(HttpHeaders.AUTHORIZATION, "Bearer " + jwtToken))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.count").value(1))
                .andExpect(jsonPath("$.threads[0].thread_id").value("thr-jdbc-sync"));

        mockMvc.perform(delete("/api/threads/thr-jdbc-sync").header(HttpHeaders.AUTHORIZATION, "Bearer " + jwtToken))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.deleted").value(true));

        mockMvc.perform(get("/api/threads")
                        .param("q", "cross-device")
                        .header(HttpHeaders.AUTHORIZATION, "Bearer " + jwtToken))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.count").value(0));

        // 7. Verify /api/auth/preferences JDBC persistence into users.preferences_json & strict key decoupling
        mockMvc.perform(
                        patch("/api/auth/preferences")
                                .header(HttpHeaders.AUTHORIZATION, "Bearer " + jwtToken)
                                .contentType(MediaType.APPLICATION_JSON)
                                .content(
                                        """
                                {
                                  "notification_enabled": true,
                                  "model_name": "gemini-4-hydrogen",
                                  "mode": "ultra",
                                  "reasoning_effort": "high",
                                  "locale": "zh-CN",
                                  "workspace_mode": "research",
                                  "theme": "dark"
                                }
                                """))
                .andExpect(status().isNoContent());

        mockMvc.perform(get("/api/auth/preferences").header(HttpHeaders.AUTHORIZATION, "Bearer " + jwtToken))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.notification_enabled").value(true))
                .andExpect(jsonPath("$.model_name").value("gemini-4-hydrogen"))
                .andExpect(jsonPath("$.mode").value("ultra"))
                .andExpect(jsonPath("$.reasoning_effort").value("high"))
                .andExpect(jsonPath("$.locale").value("zh-CN"))
                .andExpect(jsonPath("$.workspace_mode").value("research"))
                .andExpect(jsonPath("$.theme").value("dark"));

        String rawPrefsJson = jdbcTemplate.queryForObject(
                "SELECT preferences_json FROM users WHERE username = ?", String.class, "jdbcadmin");
        assertNotNull(rawPrefsJson);
        assertTrue(rawPrefsJson.contains("\"workspace_mode\":\"research\""));
        assertTrue(rawPrefsJson.contains("\"mode\":\"ultra\""));
        assertTrue(rawPrefsJson.contains("\"theme\":\"dark\""));

        // Reject legacy workspace value in agent tier mode
        mockMvc.perform(patch("/api/auth/preferences")
                        .header(HttpHeaders.AUTHORIZATION, "Bearer " + jwtToken)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"mode\":\"research\"}"))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.error").value("INVALID_ARGUMENT"));

        // Gracefully migrate legacy persisted mode="research" to workspace_mode on read
        jdbcTemplate.update(
                "UPDATE users SET preferences_json = ? WHERE username = ?", "{\"mode\":\"research\"}", "jdbcadmin");
        mockMvc.perform(get("/api/auth/preferences").header(HttpHeaders.AUTHORIZATION, "Bearer " + jwtToken))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.workspace_mode").value("research"))
                .andExpect(jsonPath("$.mode").doesNotExist());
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
                        String sys = messages.stream()
                                .filter(m -> m.getRole() == MsgRole.SYSTEM)
                                .map(Msg::getTextContent)
                                .findFirst()
                                .orElse("");
                        String tag = sys.contains("运维值守专员") ? "运维值守专员" : "企业数字员工";
                        return Flux.just(ChatResponse.builder()
                                .content(List.of(TextBlock.builder()
                                        .text("[" + tag + "] jdbc verified")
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
