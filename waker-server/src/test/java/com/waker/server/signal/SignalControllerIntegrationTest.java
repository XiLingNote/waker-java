package com.waker.server.signal;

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

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.waker.common.limiter.PriorityLlmLimiter;
import com.waker.runtime.config.WakerRuntimeProperties;
import com.waker.runtime.llm.LlmMetricsRecorder;
import com.waker.runtime.llm.LlmPriorityContext;
import com.waker.runtime.llm.PriorityGuardedModel;
import com.waker.runtime.llm.WakerLlmModelFactory;
import com.waker.runtime.signal.SignalFetchResult;
import com.waker.runtime.signal.SignalFetcher;
import com.waker.runtime.signal.SignalItem;
import com.waker.runtime.signal.WebhookSignatureVerifier;
import com.waker.sandbox.tools.UrlSafetyValidator;
import com.waker.server.scheduler.ProactiveSchedulingConfiguration;
import com.waker.storage.project.ProjectRecord;
import com.waker.storage.project.ProjectRepository;
import com.waker.storage.scheduler.NotificationOutboxRepository;
import com.waker.storage.signal.InMemoryProactiveDigestRepository;
import com.waker.storage.signal.InMemorySignalEventRepository;
import com.waker.storage.signal.InMemorySignalSourceRepository;
import com.waker.storage.signal.JdbcProactiveDigestRepository;
import com.waker.storage.signal.JdbcSignalEventRepository;
import com.waker.storage.signal.JdbcSignalSourceRepository;
import com.waker.storage.signal.ProactiveDigestRepository;
import com.waker.storage.signal.SignalEventRepository;
import com.waker.storage.signal.SignalSourceRepository;
import io.agentscope.core.message.Msg;
import io.agentscope.core.message.MsgRole;
import io.agentscope.core.message.TextBlock;
import io.agentscope.core.model.ChatResponse;
import io.agentscope.core.model.GenerateOptions;
import io.agentscope.core.model.Model;
import io.agentscope.core.model.ToolSchema;
import java.net.InetAddress;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.boot.test.context.runner.ApplicationContextRunner;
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
            "spring.datasource.url=jdbc:h2:mem:waker_signal_it;MODE=PostgreSQL;DATABASE_TO_LOWER=TRUE;DB_CLOSE_DELAY=-1",
            "spring.datasource.driver-class-name=org.h2.Driver",
            "spring.datasource.username=sa",
            "spring.datasource.password=",
            "spring.flyway.enabled=true",
            "spring.autoconfigure.exclude=org.springframework.boot.autoconfigure.data.redis.RedisAutoConfiguration,"
                    + "org.springframework.boot.autoconfigure.data.redis.RedisRepositoriesAutoConfiguration",
            "waker.auth.enabled=true",
            "waker.auth.jwt-secret=signal-integration-test-secret-key-32bytes-min",
            "waker.auth.allow-registration=false",
            "waker.runtime.workspace-root=${java.io.tmpdir}/waker-signal-it-ws",
            "waker.runtime.default-model=signal-test-model",
            "waker.runtime.state-store.type=memory",
            "waker.runtime.studio.enabled=false",
            "waker.proactive.scheduler-enabled=false",
            "waker.proactive.relevance-threshold=0.65",
            "waker.proactive.daily-budget-limit=100"
        })
@AutoConfigureMockMvc
@DirtiesContext(classMode = DirtiesContext.ClassMode.AFTER_CLASS)
class SignalControllerIntegrationTest {

    @Autowired
    private MockMvc mockMvc;

    @Autowired
    private ObjectMapper objectMapper;

    @Autowired
    private ProjectRepository projectRepository;

    @Autowired
    private SignalSourceRepository signalSourceRepository;

    @Autowired
    private SignalEventRepository signalEventRepository;

    @Autowired
    private ProactiveDigestRepository proactiveDigestRepository;

    @Autowired
    private NotificationOutboxRepository outboxRepository;

    @Test
    void fullProactivePipelineSsrfBlockingWebhookHmacAndDigestAck() throws Exception {
        assertInstanceOf(JdbcSignalSourceRepository.class, signalSourceRepository);
        assertInstanceOf(JdbcSignalEventRepository.class, signalEventRepository);
        assertInstanceOf(JdbcProactiveDigestRepository.class, proactiveDigestRepository);

        // 1. Initialize user and create owned project
        MvcResult initRes = mockMvc.perform(post("/api/auth/initialize")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"username\":\"sigadmin\",\"email\":\"sig@local\",\"password\":\"SignalPass123!\"}"))
                .andExpect(status().isOk())
                .andReturn();
        JsonNode initJson = objectMapper.readTree(initRes.getResponse().getContentAsString());
        String token = initJson.get("access_token").asText();
        String userId = initJson.get("user").get("id").asText();

        Instant now = Instant.now();
        projectRepository.create(
                new ProjectRecord("proj-sig-1", userId, "Prod SRE", "Monitoring", "", false, true, "{}", now, now));

        // 2. Reject SSRF private/metadata URLs when creating signal sources
        for (String ssrfUrl : List.of("http://127.0.0.1:8080/rss", "http://169.254.169.254/latest/meta-data/")) {
            mockMvc.perform(post("/api/signals/sources")
                            .header(HttpHeaders.AUTHORIZATION, "Bearer " + token)
                            .contentType(MediaType.APPLICATION_JSON)
                            .content(
                                    """
                                    {
                                      "project_id": "proj-sig-1",
                                      "name": "Evil Feed",
                                      "source_type": "rss",
                                      "endpoint_url": "%s"
                                    }
                                    """
                                            .formatted(ssrfUrl)))
                    .andExpect(status().isForbidden())
                    .andExpect(jsonPath("$.error").value("FORBIDDEN"));
        }

        // 3. Create valid public RSS signal source -> poll -> verify 0-token deduplication & briefing generation
        MvcResult rssCreateRes = mockMvc.perform(
                        post("/api/signals/sources")
                                .header(HttpHeaders.AUTHORIZATION, "Bearer " + token)
                                .contentType(MediaType.APPLICATION_JSON)
                                .content(
                                        """
                                {
                                  "project_id": "proj-sig-1",
                                  "employee_id": "ops-oncall",
                                  "name": "Release Feed",
                                  "source_type": "rss",
                                  "endpoint_url": "https://feeds.example.com/releases.xml",
                                  "cron_expr": "*/10 * * * *",
                                  "config": {"delivery_channel": "dingtalk"}
                                }
                                """))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.source_type").value("rss"))
                .andExpect(jsonPath("$.cron_expr").value("0 */10 * * * *"))
                .andReturn();
        String rssSourceId = objectMapper
                .readTree(rssCreateRes.getResponse().getContentAsString())
                .get("id")
                .asText();

        // Update source name via PATCH
        mockMvc.perform(patch("/api/signals/sources/" + rssSourceId)
                        .header(HttpHeaders.AUTHORIZATION, "Bearer " + token)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"name\": \"Prod Release Feed\"}"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.name").value("Prod Release Feed"));

        // Poll #1 -> 1 high-value event triggered digest + 1 low-value event skipped
        mockMvc.perform(post("/api/signals/sources/" + rssSourceId + "/poll")
                        .header(HttpHeaders.AUTHORIZATION, "Bearer " + token))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.fetched_count").value(2))
                .andExpect(jsonPath("$.new_count").value(2))
                .andExpect(jsonPath("$.deduplicated_count").value(0))
                .andExpect(jsonPath("$.triggered_count").value(1))
                .andExpect(jsonPath("$.skipped_count").value(1))
                .andExpect(jsonPath("$.digest_ids", hasSize(1)));

        int callsAfterPoll1 = StubSignalInfraConfig.LLM_CALLS.get();

        // Poll #2 -> 100% deduplicated with ZERO LLM invocations
        mockMvc.perform(post("/api/signals/sources/" + rssSourceId + "/poll")
                        .header(HttpHeaders.AUTHORIZATION, "Bearer " + token))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.new_count").value(0))
                .andExpect(jsonPath("$.deduplicated_count").value(2));
        assertEquals(callsAfterPoll1, StubSignalInfraConfig.LLM_CALLS.get());

        // 4. Create HMAC-signed Webhook source & test secret masking + 401/200 + replay dedup
        String webhookSecret = "whsec_integration_999";
        MvcResult whCreateRes = mockMvc.perform(post("/api/signals/sources")
                        .header(HttpHeaders.AUTHORIZATION, "Bearer " + token)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(
                                """
                                {
                                  "project_id": "proj-sig-1",
                                  "employee_id": "ops-oncall",
                                  "name": "Alertmanager Hook",
                                  "source_type": "webhook",
                                  "config": {"secret": "%s", "delivery_channel": "web"}
                                }
                                """
                                        .formatted(webhookSecret)))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.config.has_secret").value(true))
                .andExpect(jsonPath("$.config.secret").doesNotExist())
                .andReturn();
        String webhookSourceId = objectMapper
                .readTree(whCreateRes.getResponse().getContentAsString())
                .get("id")
                .asText();

        byte[] webhookPayload =
                "{\"id\":\"evt-wh-1\",\"title\":\"CRITICAL_OUTAGE DB Replica Lag\",\"message\":\"Replication lag > 120s\"}"
                        .getBytes(StandardCharsets.UTF_8);

        // Missing signature -> 401
        mockMvc.perform(post("/api/signals/webhook/" + webhookSourceId)
                        .header(HttpHeaders.AUTHORIZATION, "Bearer " + token)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(webhookPayload))
                .andExpect(status().isUnauthorized())
                .andExpect(jsonPath("$.error").value("UNAUTHORIZED"));

        // Invalid signature -> 401
        mockMvc.perform(post("/api/signals/webhook/" + webhookSourceId)
                        .header(HttpHeaders.AUTHORIZATION, "Bearer " + token)
                        .header(WebhookSignatureVerifier.SIGNATURE_HEADER, "sha256=deadbeef")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(webhookPayload))
                .andExpect(status().isUnauthorized());

        // Valid signature -> 200 OK & creates second proactive digest (anonymous webhook ingress without JWT)
        String validSig = WebhookSignatureVerifier.sign(webhookSecret, webhookPayload);
        mockMvc.perform(post("/api/signals/webhook/" + webhookSourceId)
                        .header(WebhookSignatureVerifier.SIGNATURE_HEADER, validSig)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(webhookPayload))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.new_count").value(1))
                .andExpect(jsonPath("$.triggered_count").value(1))
                .andExpect(jsonPath("$.digest_ids", hasSize(1)));

        // Anonymous webhook without configured secret -> 401 UNAUTHORIZED
        MvcResult noSecretCreateRes = mockMvc.perform(
                        post("/api/signals/sources")
                                .header(HttpHeaders.AUTHORIZATION, "Bearer " + token)
                                .contentType(MediaType.APPLICATION_JSON)
                                .content(
                                        """
                                {
                                  "project_id": "proj-sig-1",
                                  "employee_id": "ops-oncall",
                                  "name": "No-Secret Hook",
                                  "source_type": "webhook"
                                }
                                """))
                .andExpect(status().isOk())
                .andReturn();
        String noSecretId = objectMapper
                .readTree(noSecretCreateRes.getResponse().getContentAsString())
                .get("id")
                .asText();
        mockMvc.perform(post("/api/signals/webhook/" + noSecretId)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(webhookPayload))
                .andExpect(status().isUnauthorized())
                .andExpect(jsonPath("$.error").value("UNAUTHORIZED"));

        // Replay identical webhook -> 0 new, 1 deduplicated
        mockMvc.perform(post("/api/signals/webhook/" + webhookSourceId)
                        .header(HttpHeaders.AUTHORIZATION, "Bearer " + token)
                        .header(WebhookSignatureVerifier.SIGNATURE_HEADER, validSig)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(webhookPayload))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.new_count").value(0))
                .andExpect(jsonPath("$.deduplicated_count").value(1));

        // 5. Query events & digests + acknowledge digest
        mockMvc.perform(get("/api/signals/events")
                        .param("decision", "trigger")
                        .header(HttpHeaders.AUTHORIZATION, "Bearer " + token))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$", hasSize(2)));

        MvcResult digestsRes = mockMvc.perform(get("/api/digests")
                        .param("project_id", "proj-sig-1")
                        .header(HttpHeaders.AUTHORIZATION, "Bearer " + token))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$", hasSize(2)))
                .andReturn();
        String firstDigestId = objectMapper
                .readTree(digestsRes.getResponse().getContentAsString())
                .get(0)
                .get("id")
                .asText();

        mockMvc.perform(get("/api/digests/" + firstDigestId).header(HttpHeaders.AUTHORIZATION, "Bearer " + token))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.delivery_status").value("pending"));

        mockMvc.perform(post("/api/digests/" + firstDigestId + "/ack")
                        .header(HttpHeaders.AUTHORIZATION, "Bearer " + token))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.delivery_status").value("acknowledged"));

        // Verify all background LLM calls ran under BACKGROUND priority and outbox captured notifications
        assertTrue(StubSignalInfraConfig.OBSERVED_PRIORITIES.stream()
                .allMatch(p -> p == PriorityLlmLimiter.Priority.BACKGROUND));
        assertEquals(2, outboxRepository.listByUser(userId, 20).size());

        // Cleanup source
        mockMvc.perform(delete("/api/signals/sources/" + rssSourceId)
                        .header(HttpHeaders.AUTHORIZATION, "Bearer " + token))
                .andExpect(status().isOk());
    }

    @Test
    void registersInMemoryFallbackBeansWhenNoJdbcTemplateIsConfigured() {
        new ApplicationContextRunner()
                .withUserConfiguration(ProactiveSchedulingConfiguration.class)
                .run(ctx -> {
                    assertInstanceOf(InMemorySignalSourceRepository.class, ctx.getBean(SignalSourceRepository.class));
                    assertInstanceOf(InMemorySignalEventRepository.class, ctx.getBean(SignalEventRepository.class));
                    assertInstanceOf(
                            InMemoryProactiveDigestRepository.class, ctx.getBean(ProactiveDigestRepository.class));
                    assertInstanceOf(
                            com.waker.storage.scheduler.InMemoryScheduledTaskRepository.class,
                            ctx.getBean(com.waker.storage.scheduler.ScheduledTaskRepository.class));
                    assertInstanceOf(
                            com.waker.storage.scheduler.InMemoryScheduledTaskRunRepository.class,
                            ctx.getBean(com.waker.storage.scheduler.ScheduledTaskRunRepository.class));
                    assertInstanceOf(
                            com.waker.storage.scheduler.InMemoryNotificationOutboxRepository.class,
                            ctx.getBean(com.waker.storage.scheduler.NotificationOutboxRepository.class));
                });
    }

    @TestConfiguration
    static class StubSignalInfraConfig {

        static final AtomicInteger LLM_CALLS = new AtomicInteger();
        static final CopyOnWriteArrayList<PriorityLlmLimiter.Priority> OBSERVED_PRIORITIES =
                new CopyOnWriteArrayList<>();

        @Bean
        @Primary
        UrlSafetyValidator testUrlSafetyValidator() {
            return new UrlSafetyValidator(host -> {
                try {
                    if ("feeds.example.com".equalsIgnoreCase(host) || "repo.example.com".equalsIgnoreCase(host)) {
                        return new InetAddress[] {
                            InetAddress.getByAddress(host, new byte[] {93, (byte) 184, (byte) 216, 34})
                        };
                    }
                    return InetAddress.getAllByName(host);
                } catch (Exception ex) {
                    throw new RuntimeException(ex);
                }
            });
        }

        @Bean
        @Primary
        SignalFetcher stubSignalFetcher() {
            return source -> new SignalFetchResult(
                    List.of(
                            new SignalItem(
                                    "CRITICAL_MEMORY_LEAK in v2.4.0",
                                    "https://feeds.example.com/v2.4.0",
                                    "OOM observed under load",
                                    "rel-240",
                                    Instant.parse("2026-12-11T10:00:00Z"),
                                    Map.of()),
                            new SignalItem(
                                    "MINOR_DOCS update",
                                    "https://feeds.example.com/docs",
                                    "Updated changelog formatting",
                                    "rel-docs",
                                    Instant.parse("2026-12-11T10:05:00Z"),
                                    Map.of())),
                    null);
        }

        @Bean
        @Primary
        WakerLlmModelFactory stubSignalLlmModelFactory(
                WakerRuntimeProperties properties, PriorityLlmLimiter limiter, LlmMetricsRecorder metricsRecorder) {
            return modelName -> {
                String resolved = (modelName == null || modelName.isBlank()) ? properties.defaultModel() : modelName;
                Model delegate = new Model() {
                    @Override
                    public Flux<ChatResponse> stream(
                            List<Msg> messages, List<ToolSchema> tools, GenerateOptions options) {
                        return Flux.deferContextual(ctxView -> {
                            LLM_CALLS.incrementAndGet();
                            OBSERVED_PRIORITIES.add(LlmPriorityContext.resolve(ctxView));
                            String userMsg = messages.stream()
                                    .filter(m -> m.getRole() == MsgRole.USER)
                                    .reduce((a, b) -> b)
                                    .map(Msg::getTextContent)
                                    .orElse("");
                            String reply;
                            if (userMsg.contains("actionable Markdown briefing")) {
                                reply = "## Incident Briefing\n\n- Immediate action required by Ops On-Call.";
                            } else if (userMsg.contains("CRITICAL_")) {
                                reply =
                                        "{\"score\": 0.91, \"decision\": \"trigger\", \"urgency\": \"high\", \"reason\": \"Critical service impact\"}";
                            } else {
                                reply =
                                        "{\"score\": 0.15, \"decision\": \"skip\", \"urgency\": \"low\", \"reason\": \"Low priority docs change\"}";
                            }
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
