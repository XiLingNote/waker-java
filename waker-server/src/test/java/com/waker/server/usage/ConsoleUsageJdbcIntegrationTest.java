package com.waker.server.usage;

import static org.hamcrest.Matchers.hasSize;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.waker.runtime.agent.RunRecorder;
import com.waker.storage.run.JdbcRunRepository;
import com.waker.storage.run.RunRepository;
import java.time.Instant;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.http.HttpHeaders;
import org.springframework.http.MediaType;
import org.springframework.test.annotation.DirtiesContext;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.MvcResult;

@SpringBootTest(
        webEnvironment = SpringBootTest.WebEnvironment.MOCK,
        properties = {
            "spring.datasource.url=jdbc:h2:mem:waker_b3_jdbc_usage;MODE=PostgreSQL;DATABASE_TO_LOWER=TRUE;DB_CLOSE_DELAY=-1",
            "spring.datasource.driver-class-name=org.h2.Driver",
            "spring.datasource.username=sa",
            "spring.datasource.password=",
            "spring.flyway.enabled=true",
            "spring.autoconfigure.exclude=org.springframework.boot.autoconfigure.data.redis.RedisAutoConfiguration,"
                    + "org.springframework.boot.autoconfigure.data.redis.RedisRepositoriesAutoConfiguration",
            "waker.auth.enabled=true",
            "waker.auth.jwt-secret=b3-jdbc-usage-test-secret-key-min32bytes",
            "waker.runtime.workspace-root=${java.io.tmpdir}/waker-b3-jdbc-rt-${random.uuid}",
            "waker.runtime.skills.shared-root=${java.io.tmpdir}/waker-b3-jdbc-skills-${random.uuid}",
            "waker.workspace.data-dir=${java.io.tmpdir}/waker-b3-jdbc-ws-${random.uuid}"
        })
@AutoConfigureMockMvc
@DirtiesContext(classMode = DirtiesContext.ClassMode.AFTER_CLASS)
class ConsoleUsageJdbcIntegrationTest {

    @Autowired
    private MockMvc mockMvc;

    @Autowired
    private ObjectMapper objectMapper;

    @Autowired
    private RunRepository runRepository;

    @Autowired
    private RunRecorder runRecorder;

    @Test
    void persistsRunsThroughJdbcAndAggregatesUsageAcrossFlywaySchema() throws Exception {
        assertInstanceOf(JdbcRunRepository.class, runRepository);

        MvcResult initRes = mockMvc.perform(post("/api/auth/initialize")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"username\":\"jdbc_usage\",\"email\":\"ju@local\",\"password\":\"StrongJdbc1!\"}"))
                .andExpect(status().isOk())
                .andReturn();
        JsonNode root = objectMapper.readTree(initRes.getResponse().getContentAsString());
        String auth = "Bearer " + root.get("access_token").asText();
        String userId = root.get("user").get("id").asText();

        Instant now = Instant.now();
        // PersistentRunRecorder lazily provisions threads_meta so FK runs.thread_id -> threads_meta succeeds cleanly
        runRecorder.recordRun(new RunRecorder.RecordedRun(
                "run-jdbc-1",
                "thr-jdbc-lazy",
                userId,
                "research-analyst",
                "completed",
                "gemini-3.5-flash-lite",
                1100,
                350,
                250,
                1450,
                1100,
                1,
                false,
                now.minusSeconds(10),
                now.minusSeconds(6),
                null,
                null));

        mockMvc.perform(get("/api/console/usage").param("days", "7").header(HttpHeaders.AUTHORIZATION, auth))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.totals.runs").value(1))
                .andExpect(jsonPath("$.totals.input_tokens").value(1100))
                .andExpect(jsonPath("$.totals.output_tokens").value(350))
                .andExpect(jsonPath("$.totals.cached_tokens").value(250))
                .andExpect(jsonPath("$.totals.total_tokens").value(1450))
                .andExpect(jsonPath("$.models[0].model_name").value("gemini-3.5-flash-lite"));

        mockMvc.perform(get("/api/console/runs").header(HttpHeaders.AUTHORIZATION, auth))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.total").value(1))
                .andExpect(jsonPath("$.items", hasSize(1)))
                .andExpect(jsonPath("$.items[0].run_id").value("run-jdbc-1"))
                .andExpect(jsonPath("$.items[0].duration_ms").value(4000));

        mockMvc.perform(get("/api/threads/thr-jdbc-lazy/usage").header(HttpHeaders.AUTHORIZATION, auth))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.totals.total_tokens").value(1450))
                .andExpect(jsonPath("$.context_tokens").value(1100))
                .andExpect(jsonPath("$.context_window").value(1_048_576));
    }
}
