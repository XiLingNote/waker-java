package com.waker.server.scheduler;

import static org.hamcrest.Matchers.hasSize;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.delete;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.patch;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.waker.common.limiter.PriorityLlmLimiter;
import com.waker.runtime.config.WakerRuntimeProperties;
import com.waker.runtime.llm.LlmMetricsRecorder;
import com.waker.runtime.llm.LlmPriorityContext;
import com.waker.runtime.llm.PriorityGuardedModel;
import com.waker.runtime.llm.WakerLlmModelFactory;
import com.waker.storage.scheduler.JdbcNotificationOutboxRepository;
import com.waker.storage.scheduler.JdbcScheduledTaskRepository;
import com.waker.storage.scheduler.JdbcScheduledTaskRunRepository;
import com.waker.storage.scheduler.NotificationOutboxRepository;
import com.waker.storage.scheduler.ScheduledTaskRepository;
import com.waker.storage.scheduler.ScheduledTaskRunRepository;
import io.agentscope.core.message.Msg;
import io.agentscope.core.message.MsgRole;
import io.agentscope.core.message.TextBlock;
import io.agentscope.core.model.ChatResponse;
import io.agentscope.core.model.GenerateOptions;
import io.agentscope.core.model.Model;
import io.agentscope.core.model.ToolSchema;
import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;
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
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.MvcResult;
import reactor.core.publisher.Flux;

@SpringBootTest(
        webEnvironment = SpringBootTest.WebEnvironment.MOCK,
        properties = {
            "spring.datasource.url=jdbc:h2:mem:waker_sched_it;MODE=PostgreSQL;DATABASE_TO_LOWER=TRUE;DB_CLOSE_DELAY=-1",
            "spring.datasource.driver-class-name=org.h2.Driver",
            "spring.datasource.username=sa",
            "spring.datasource.password=",
            "spring.flyway.enabled=true",
            "spring.autoconfigure.exclude=org.springframework.boot.autoconfigure.data.redis.RedisAutoConfiguration,"
                    + "org.springframework.boot.autoconfigure.data.redis.RedisRepositoriesAutoConfiguration",
            "waker.auth.enabled=true",
            "waker.auth.jwt-secret=scheduler-integration-test-secret-key-32bytes",
            "waker.auth.allow-registration=true",
            "waker.runtime.workspace-root=${java.io.tmpdir}/waker-sched-it-ws",
            "waker.runtime.default-model=sched-test-model",
            "waker.runtime.state-store.type=memory",
            "waker.runtime.studio.enabled=false",
            "waker.proactive.scheduler-enabled=false"
        })
@AutoConfigureMockMvc
@DirtiesContext(classMode = DirtiesContext.ClassMode.AFTER_CLASS)
class ScheduledTaskControllerIntegrationTest {

    @Autowired
    private MockMvc mockMvc;

    @Autowired
    private ObjectMapper objectMapper;

    @Autowired
    private ScheduledTaskRepository taskRepository;

    @Autowired
    private ScheduledTaskRunRepository runRepository;

    @Autowired
    private NotificationOutboxRepository outboxRepository;

    @Test
    void fullScheduledTaskCrudPauseResumeTriggerAutoStopAndOutboxPersistence() throws Exception {
        assertInstanceOf(JdbcScheduledTaskRepository.class, taskRepository);
        assertInstanceOf(JdbcScheduledTaskRunRepository.class, runRepository);
        assertInstanceOf(JdbcNotificationOutboxRepository.class, outboxRepository);

        // 1. Initialize primary user and secondary user
        MvcResult initRes = mockMvc.perform(
                        post("/api/auth/initialize")
                                .contentType(MediaType.APPLICATION_JSON)
                                .content(
                                        "{\"username\":\"schedadmin\",\"email\":\"sched@local\",\"password\":\"SchedPass123!\"}"))
                .andExpect(status().isOk())
                .andReturn();
        String adminToken = objectMapper
                .readTree(initRes.getResponse().getContentAsString())
                .get("access_token")
                .asText();

        MvcResult regRes = mockMvc.perform(
                        post("/api/auth/register")
                                .contentType(MediaType.APPLICATION_JSON)
                                .content(
                                        "{\"username\":\"otheruser\",\"email\":\"other@local\",\"password\":\"OtherPass123!\"}"))
                .andExpect(status().isOk())
                .andReturn();
        String otherToken = objectMapper
                .readTree(regRes.getResponse().getContentAsString())
                .get("access_token")
                .asText();

        // 2. Preview cron
        mockMvc.perform(post("/api/scheduled-tasks/preview-cron")
                        .header(HttpHeaders.AUTHORIZATION, "Bearer " + adminToken)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"cron_expression\":\"*/15 * * * *\",\"timezone\":\"Asia/Shanghai\",\"count\":3}"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.cron_expression").value("0 */15 * * * *"))
                .andExpect(jsonPath("$.timezone").value("Asia/Shanghai"))
                .andExpect(jsonPath("$.next_runs", hasSize(3)));

        // 3. Create scheduled task with stop condition and notification channel
        String createPayload =
                """
                {
                  "name": "Daily Watch",
                  "thread_id": "th-sched-1",
                  "schedule_type": "cron",
                  "cron_expression": "0 9 * * *",
                  "timezone": "Asia/Shanghai",
                  "prompt": "Check deployment readiness [FORCE_STOP]",
                  "stop_condition": "Deployment finished",
                  "notification_config": {"channels": ["dingtalk", "web"], "employee_id": "ops-oncall"}
                }
                """;
        MvcResult createRes = mockMvc.perform(post("/api/scheduled-tasks")
                        .header(HttpHeaders.AUTHORIZATION, "Bearer " + adminToken)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(createPayload))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.name").value("Daily Watch"))
                .andExpect(jsonPath("$.status").value("active"))
                .andReturn();
        String taskId = objectMapper
                .readTree(createRes.getResponse().getContentAsString())
                .get("id")
                .asText();

        // 4. Cross-user ownership check
        mockMvc.perform(get("/api/scheduled-tasks/" + taskId).header(HttpHeaders.AUTHORIZATION, "Bearer " + otherToken))
                .andExpect(status().isNotFound());

        // 5. Pause -> Resume
        mockMvc.perform(post("/api/scheduled-tasks/" + taskId + "/pause")
                        .header(HttpHeaders.AUTHORIZATION, "Bearer " + adminToken))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.status").value("paused"));

        mockMvc.perform(post("/api/scheduled-tasks/" + taskId + "/resume")
                        .header(HttpHeaders.AUTHORIZATION, "Bearer " + adminToken))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.status").value("active"));

        // 6. Manual trigger -> hits stub LLM in BACKGROUND priority -> returns [STOP_SCHEDULE] -> task becomes stopped
        mockMvc.perform(post("/api/scheduled-tasks/" + taskId + "/trigger")
                        .header(HttpHeaders.AUTHORIZATION, "Bearer " + adminToken))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.status").value("stopped"))
                .andExpect(jsonPath("$.stop_triggered").value(true));

        mockMvc.perform(get("/api/scheduled-tasks/" + taskId).header(HttpHeaders.AUTHORIZATION, "Bearer " + adminToken))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.status").value("stopped"));

        // 7. Verify runs history & outbox entries in JDBC
        mockMvc.perform(get("/api/scheduled-tasks/" + taskId + "/runs")
                        .header(HttpHeaders.AUTHORIZATION, "Bearer " + adminToken))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$", hasSize(1)))
                .andExpect(jsonPath("$[0].trigger_type").value("manual"))
                .andExpect(jsonPath("$[0].stop_triggered").value(true));

        assertEquals(2, outboxRepository.listByTask(taskId).size());
        assertTrue(StubConfig.OBSERVED_PRIORITIES.stream().allMatch(p -> p == PriorityLlmLimiter.Priority.BACKGROUND));

        // 8. Delete task
        mockMvc.perform(delete("/api/scheduled-tasks/" + taskId)
                        .header(HttpHeaders.AUTHORIZATION, "Bearer " + adminToken))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.status").value("deleted"));

        mockMvc.perform(get("/api/scheduled-tasks").header(HttpHeaders.AUTHORIZATION, "Bearer " + adminToken))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$", hasSize(0)));

        // 9. Interval validation (<60s rejected) & creation with interval_value/interval_unit + max_runs + end_at
        mockMvc.perform(
                        post("/api/scheduled-tasks")
                                .header(HttpHeaders.AUTHORIZATION, "Bearer " + adminToken)
                                .contentType(MediaType.APPLICATION_JSON)
                                .content(
                                        """
                                {
                                  "name": "Invalid Interval",
                                  "schedule_type": "interval",
                                  "interval_seconds": 30,
                                  "timezone": "UTC",
                                  "prompt": "ping"
                                }
                                """))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.error").value("INVALID_ARGUMENT"));

        String endAtIso = java.time.Instant.now().plusSeconds(7200).toString();
        String intervalCreatePayload =
                """
                {
                  "name": "Interval Poll",
                  "schedule_type": "interval",
                  "interval_value": 5,
                  "interval_unit": "minutes",
                  "timezone": "Asia/Shanghai",
                  "prompt": "Summarize status cleanly",
                  "max_runs": 2,
                  "end_at": "%s"
                }
                """
                        .formatted(endAtIso);
        MvcResult intervalRes = mockMvc.perform(post("/api/scheduled-tasks")
                        .header(HttpHeaders.AUTHORIZATION, "Bearer " + adminToken)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(intervalCreatePayload))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.schedule_type").value("interval"))
                .andExpect(jsonPath("$.interval_seconds").value(300))
                .andExpect(jsonPath("$.max_runs").value(2))
                .andExpect(jsonPath("$.run_count").value(0))
                .andExpect(jsonPath("$.status").value("active"))
                .andReturn();
        String intervalTaskId = objectMapper
                .readTree(intervalRes.getResponse().getContentAsString())
                .get("id")
                .asText();

        // 10. PATCH inline editing (name, prompt, interval_seconds, stop_condition)
        mockMvc.perform(
                        patch("/api/scheduled-tasks/" + intervalTaskId)
                                .header(HttpHeaders.AUTHORIZATION, "Bearer " + adminToken)
                                .contentType(MediaType.APPLICATION_JSON)
                                .content(
                                        """
                                {
                                  "name": "Interval Poll Updated",
                                  "interval_seconds": 600,
                                  "prompt": "Summarize updated status cleanly",
                                  "stop_condition": "No more alerts"
                                }
                                """))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.name").value("Interval Poll Updated"))
                .andExpect(jsonPath("$.interval_seconds").value(600))
                .andExpect(jsonPath("$.stop_condition").value("No more alerts"));

        // 11. Trigger twice -> reaches max_runs=2 -> auto-marks completed
        mockMvc.perform(post("/api/scheduled-tasks/" + intervalTaskId + "/trigger")
                        .header(HttpHeaders.AUTHORIZATION, "Bearer " + adminToken))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.status").value("completed"));

        mockMvc.perform(get("/api/scheduled-tasks/" + intervalTaskId)
                        .header(HttpHeaders.AUTHORIZATION, "Bearer " + adminToken))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.run_count").value(1))
                .andExpect(jsonPath("$.status").value("active"));

        mockMvc.perform(post("/api/scheduled-tasks/" + intervalTaskId + "/trigger")
                        .header(HttpHeaders.AUTHORIZATION, "Bearer " + adminToken))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.status").value("completed"));

        mockMvc.perform(get("/api/scheduled-tasks/" + intervalTaskId)
                        .header(HttpHeaders.AUTHORIZATION, "Bearer " + adminToken))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.run_count").value(2))
                .andExpect(jsonPath("$.status").value("completed"));

        // Resuming without increasing max_runs returns 409 CONFLICT
        mockMvc.perform(post("/api/scheduled-tasks/" + intervalTaskId + "/resume")
                        .header(HttpHeaders.AUTHORIZATION, "Bearer " + adminToken))
                .andExpect(status().isConflict());

        // Raising max_runs and setting status active via PATCH revives task
        mockMvc.perform(patch("/api/scheduled-tasks/" + intervalTaskId)
                        .header(HttpHeaders.AUTHORIZATION, "Bearer " + adminToken)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"max_runs\": 5, \"status\": \"active\"}"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.max_runs").value(5))
                .andExpect(jsonPath("$.status").value("active"));
    }

    @TestConfiguration
    static class StubConfig {

        static final CopyOnWriteArrayList<PriorityLlmLimiter.Priority> OBSERVED_PRIORITIES =
                new CopyOnWriteArrayList<>();

        @Bean
        @Primary
        WakerLlmModelFactory stubSchedulerModelFactory(
                WakerRuntimeProperties properties, PriorityLlmLimiter limiter, LlmMetricsRecorder metricsRecorder) {
            return modelName -> {
                String resolved = (modelName == null || modelName.isBlank()) ? properties.defaultModel() : modelName;
                Model delegate = new Model() {
                    @Override
                    public Flux<ChatResponse> stream(
                            List<Msg> messages, List<ToolSchema> tools, GenerateOptions options) {
                        return Flux.deferContextual(ctxView -> {
                            OBSERVED_PRIORITIES.add(LlmPriorityContext.resolve(ctxView));
                            String userText = messages.stream()
                                    .filter(m -> m.getRole() == MsgRole.USER)
                                    .reduce((a, b) -> b)
                                    .map(Msg::getTextContent)
                                    .orElse("");
                            String reply = userText.contains("[FORCE_STOP]")
                                    ? "Deployment complete [STOP_SCHEDULE]"
                                    : "Scheduled task executed cleanly";
                            return Flux.just(ChatResponse.builder()
                                    .content(List.of(
                                            TextBlock.builder().text(reply).build()))
                                    .finishReason("stop")
                                    .build());
                        });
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
