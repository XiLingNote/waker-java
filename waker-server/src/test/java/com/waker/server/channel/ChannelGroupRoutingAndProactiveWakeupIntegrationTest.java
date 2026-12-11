package com.waker.server.channel;

import static org.hamcrest.Matchers.containsString;
import static org.hamcrest.Matchers.hasSize;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.delete;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.header;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.dingtalk.open.app.api.models.bot.ChatbotMessage;
import com.dingtalk.open.app.api.models.bot.MessageContent;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.waker.common.limiter.PriorityLlmLimiter;
import com.waker.runtime.agent.DigitalEmployeeAgentFactory;
import com.waker.runtime.config.WakerRuntimeProperties;
import com.waker.runtime.employee.DigitalEmployeeProfile;
import com.waker.runtime.employee.DigitalEmployeeRegistry;
import com.waker.runtime.employee.InMemoryDigitalEmployeeRegistry;
import com.waker.runtime.llm.LlmMetricsRecorder;
import com.waker.runtime.llm.LlmPriorityContext;
import com.waker.runtime.llm.PriorityGuardedModel;
import com.waker.runtime.llm.WakerLlmModelFactory;
import com.waker.runtime.signal.DailyBackgroundBudget;
import com.waker.runtime.signal.RelevanceGate;
import com.waker.runtime.signal.RelevanceGateResult;
import com.waker.runtime.studio.AgentScopeStudioLifecycle;
import com.waker.server.channel.dingtalk.DingTalkStreamChannel;
import com.waker.server.channel.dingtalk.DingTalkStreamTransport;
import com.waker.server.channel.policy.ProactiveImDispatcher;
import com.waker.server.channel.policy.ProactiveSessionTracker;
import com.waker.server.channel.wechat.WechatApiClient;
import com.waker.server.channel.wechat.WechatStreamChannel;
import com.waker.storage.channel.ChannelConnectCodeRepository;
import com.waker.storage.channel.ChannelConnectionRepository;
import com.waker.storage.channel.ChannelRuntimeConfigRepository;
import com.waker.storage.channel.ChannelSecretCrypto;
import com.waker.storage.channel.ChannelThreadBindingRecord;
import com.waker.storage.channel.ChannelThreadBindingRepository;
import com.waker.storage.channel.InMemoryChannelConnectCodeRepository;
import com.waker.storage.channel.InMemoryChannelConnectionRepository;
import com.waker.storage.channel.InMemoryChannelRuntimeConfigRepository;
import com.waker.storage.channel.InMemoryChannelThreadBindingRepository;
import com.waker.storage.channel.JdbcChannelConnectCodeRepository;
import com.waker.storage.channel.JdbcChannelConnectionRepository;
import com.waker.storage.channel.JdbcChannelRuntimeConfigRepository;
import com.waker.storage.channel.JdbcChannelThreadBindingRepository;
import com.waker.storage.project.ProjectRecord;
import com.waker.storage.project.ProjectRepository;
import com.waker.storage.scheduler.InMemoryNotificationOutboxRepository;
import com.waker.storage.scheduler.NotificationOutboxRecord;
import com.waker.storage.scheduler.NotificationOutboxRepository;
import com.waker.storage.signal.InMemoryProactiveDigestRepository;
import com.waker.storage.signal.ProactiveDigestRecord;
import com.waker.storage.signal.ProactiveDigestRepository;
import com.waker.storage.signal.SignalEventRecord;
import com.waker.storage.signal.SignalEventRepository;
import com.waker.storage.signal.SignalSourceRecord;
import com.waker.storage.signal.SignalSourceRepository;
import io.agentscope.core.message.Msg;
import io.agentscope.core.message.MsgRole;
import io.agentscope.core.message.TextBlock;
import io.agentscope.core.model.ChatResponse;
import io.agentscope.core.model.GenerateOptions;
import io.agentscope.core.model.Model;
import io.agentscope.core.model.ToolSchema;
import io.agentscope.core.state.AgentStateStore;
import io.agentscope.core.state.InMemoryAgentStateStore;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Consumer;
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
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.annotation.DirtiesContext;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.MvcResult;
import reactor.core.publisher.Flux;

@SpringBootTest(
        webEnvironment = SpringBootTest.WebEnvironment.MOCK,
        properties = {
            "spring.datasource.url=jdbc:h2:mem:waker_channels_it;MODE=PostgreSQL;DATABASE_TO_LOWER=TRUE;DB_CLOSE_DELAY=-1",
            "spring.datasource.driver-class-name=org.h2.Driver",
            "spring.datasource.username=sa",
            "spring.datasource.password=",
            "spring.flyway.enabled=true",
            "spring.autoconfigure.exclude=org.springframework.boot.autoconfigure.data.redis.RedisAutoConfiguration,"
                    + "org.springframework.boot.autoconfigure.data.redis.RedisRepositoriesAutoConfiguration",
            "waker.auth.enabled=true",
            "waker.auth.jwt-secret=channels-integration-test-secret-key-32bytes-min",
            "waker.auth.allow-registration=true",
            "waker.runtime.workspace-root=${java.io.tmpdir}/waker-channels-it-ws",
            "waker.runtime.default-model=channels-test-model",
            "waker.runtime.state-store.type=memory",
            "waker.runtime.studio.enabled=false",
            "waker.proactive.scheduler-enabled=false",
            "waker.channels.enabled=true",
            "waker.channels.proactive-dispatch-enabled=false"
        })
@AutoConfigureMockMvc
@DirtiesContext(classMode = DirtiesContext.ClassMode.AFTER_CLASS)
class ChannelGroupRoutingAndProactiveWakeupIntegrationTest {

    record RecordedLlmCall(
            PriorityLlmLimiter.Priority priority, String systemPrompt, List<String> userAndAssistantTexts) {}

    record SentWechatReply(String toUserId, String contextToken, String text) {}

    static final AtomicReference<Consumer<ChatbotMessage>> DINGTALK_LISTENER = new AtomicReference<>();
    static final List<String> DINGTALK_REPLIES = new CopyOnWriteArrayList<>();
    static final List<String> DINGTALK_OUTBOX_RECEIPTS = new CopyOnWriteArrayList<>();
    static final AtomicInteger DINGTALK_OUTBOX_SEQ = new AtomicInteger(1);

    static final List<SentWechatReply> WECHAT_REPLIES = new CopyOnWriteArrayList<>();
    static final CopyOnWriteArrayList<Map<String, Object>> WECHAT_POLL_QUEUE = new CopyOnWriteArrayList<>();
    static final List<RecordedLlmCall> RECORDED_LLM_CALLS = new CopyOnWriteArrayList<>();

    @Autowired
    private MockMvc mockMvc;

    @Autowired
    private ObjectMapper objectMapper;

    @Autowired
    private JdbcTemplate jdbcTemplate;

    @Autowired
    private ChannelThreadBindingRepository bindingRepository;

    @Autowired
    private ChannelConnectionRepository connectionRepository;

    @Autowired
    private ChannelConnectCodeRepository connectCodeRepository;

    @Autowired
    private ChannelRuntimeConfigRepository runtimeConfigRepository;

    @Autowired
    private DigitalEmployeeRegistry employeeRegistry;

    @Autowired
    private ProjectRepository projectRepository;

    @Autowired
    private SignalSourceRepository signalSourceRepository;

    @Autowired
    private SignalEventRepository signalEventRepository;

    @Autowired
    private ProactiveDigestRepository digestRepository;

    @Autowired
    private NotificationOutboxRepository outboxRepository;

    @Autowired
    private RelevanceGate relevanceGate;

    @Autowired
    private AgentStateStore agentStateStore;

    @Autowired
    private DingTalkStreamChannel dingTalkStreamChannel;

    @Autowired
    private WechatStreamChannel wechatStreamChannel;

    @Autowired
    private ProactiveSessionTracker proactiveSessionTracker;

    @Test
    void fullEndToEndChannelsRestApiGroupEmployeeRoutingAndProactiveWakeup() throws Exception {
        DINGTALK_REPLIES.clear();
        DINGTALK_OUTBOX_RECEIPTS.clear();
        WECHAT_REPLIES.clear();
        WECHAT_POLL_QUEUE.clear();
        RECORDED_LLM_CALLS.clear();

        // 0. Verify JDBC repositories are active in Flyway profile
        assertInstanceOf(JdbcChannelThreadBindingRepository.class, bindingRepository);
        assertInstanceOf(JdbcChannelConnectionRepository.class, connectionRepository);
        assertInstanceOf(JdbcChannelConnectCodeRepository.class, connectCodeRepository);
        assertInstanceOf(JdbcChannelRuntimeConfigRepository.class, runtimeConfigRepository);

        // Register a Chinese-named digital employee to verify multilingual @mention matching
        employeeRegistry.save(DigitalEmployeeProfile.builder()
                .employeeId("cn-researcher")
                .name("技术调研分析师")
                .role("Tech Research")
                .systemPrompt("You are 技术调研分析师 (cn-researcher).")
                .enabled(true)
                .build());

        // 1. Initialize admin & register regular user
        String adminToken = initializeAdmin("chan_admin", "AdminPass123!");
        MvcResult regRes = mockMvc.perform(post("/api/auth/register")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(
                                "{\"username\":\"alice_im\",\"email\":\"alice@local\",\"password\":\"AlicePass123!\"}"))
                .andExpect(status().isOk())
                .andReturn();
        JsonNode regJson = objectMapper.readTree(regRes.getResponse().getContentAsString());
        String userToken = regJson.get("access_token").asText();
        String aliceUserId = regJson.get("user").get("id").asText();

        // 2. Non-admin cannot configure runtime credentials (403)
        mockMvc.perform(post("/api/channels/dingtalk/runtime-config")
                        .header(HttpHeaders.AUTHORIZATION, "Bearer " + userToken)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"values\":{\"client_id\":\"cid\",\"client_secret\":\"csec\"}}"))
                .andExpect(status().isForbidden());

        // 3. Admin configures DingTalk runtime credentials; response masks client_secret and DB stores encrypted
        // ciphertext
        mockMvc.perform(
                        post("/api/channels/dingtalk/runtime-config")
                                .header(HttpHeaders.AUTHORIZATION, "Bearer " + adminToken)
                                .contentType(MediaType.APPLICATION_JSON)
                                .content(
                                        "{\"values\":{\"client_id\":\"dt-client-01\",\"client_secret\":\"dt-super-secret-val\"}}"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.provider").value("dingtalk"))
                .andExpect(jsonPath("$.configured").value(true))
                .andExpect(jsonPath("$.connectable").value(true))
                .andExpect(jsonPath("$.credential_values.client_id").value("dt-client-01"))
                .andExpect(jsonPath("$.credential_values.client_secret").value("********"));

        String rawDbConfig = jdbcTemplate.queryForObject(
                "SELECT config_json FROM channel_runtime_configs WHERE provider = 'dingtalk'", String.class);
        assertFalse(rawDbConfig.contains("dt-super-secret-val"));
        assertTrue(rawDbConfig.contains(ChannelSecretCrypto.ENCRYPTED_PREFIX));

        // 4. Providers list & generate one-time /connect code for Alice
        mockMvc.perform(get("/api/channels/providers").header(HttpHeaders.AUTHORIZATION, "Bearer " + userToken))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.enabled").value(true))
                .andExpect(jsonPath("$.providers", hasSize(2)));

        MvcResult connectRes = mockMvc.perform(post("/api/channels/dingtalk/connect")
                        .header(HttpHeaders.AUTHORIZATION, "Bearer " + userToken)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"group_name\":\"SRE War Room\"}"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.provider").value("dingtalk"))
                .andExpect(jsonPath("$.mode").value("binding_code"))
                .andReturn();
        String dtCode = objectMapper
                .readTree(connectRes.getResponse().getContentAsString())
                .get("code")
                .asText();

        // 5. Unbound DingTalk user gets binding guidance
        DINGTALK_LISTENER.get().accept(dingTalkMsg("m-unbound", "staff-alice", "grp-sre-1", "2", "你好", "SRE War Room"));
        assertEquals(1, DINGTALK_REPLIES.size());
        assertTrue(DINGTALK_REPLIES.get(0).contains("/connect"));

        // 6. Bind Alice via group @bot /connect <code>
        DINGTALK_LISTENER
                .get()
                .accept(dingTalkMsg(
                        "m-connect", "staff-alice", "grp-sre-1", "2", "@bot /connect " + dtCode, "SRE War Room"));
        assertEquals(2, DINGTALK_REPLIES.size());
        assertTrue(DINGTALK_REPLIES.get(1).contains("绑定成功"));

        // 7. Group chat @employee task routing & session isolation
        // 7a. @ops-oncall -> routes to ops-oncall
        DINGTALK_LISTENER
                .get()
                .accept(dingTalkMsg(
                        "m-grp-ops", "staff-alice", "grp-sre-1", "2", "@ops-oncall 排查内存 OOM", "SRE War Room"));
        assertEquals(3, DINGTALK_REPLIES.size());
        assertTrue(DINGTALK_REPLIES.get(2).contains("Ops On-Call"));
        assertTrue(DINGTALK_REPLIES.get(2).contains("排查内存 OOM"));
        ChannelThreadBindingRecord opsBinding = bindingRepository
                .findByChannelAndExternal("dingtalk", "grp-sre-1", "staff-alice")
                .orElseThrow();
        assertEquals("ops-oncall", opsBinding.employeeId());
        String opsSessionId = opsBinding.sessionId();

        // 7b. @research-analyst -> switches to research-analyst with isolated sessionId
        DINGTALK_LISTENER
                .get()
                .accept(dingTalkMsg(
                        "m-grp-res",
                        "staff-alice",
                        "grp-sre-1",
                        "2",
                        "@WakerBot @research-analyst 分析竞品趋势",
                        "SRE War Room"));
        assertEquals(4, DINGTALK_REPLIES.size());
        assertTrue(DINGTALK_REPLIES.get(3).contains("Research Analyst"));
        assertTrue(DINGTALK_REPLIES.get(3).contains("分析竞品趋势"));
        ChannelThreadBindingRecord resBinding = bindingRepository
                .findByChannelAndExternal("dingtalk", "grp-sre-1", "staff-alice")
                .orElseThrow();
        assertEquals("research-analyst", resBinding.employeeId());
        assertNotEquals(opsSessionId, resBinding.sessionId());
        // Verify research-analyst's LLM call history does NOT contain ops-oncall's "排查内存 OOM"
        RecordedLlmCall lastResCall = RECORDED_LLM_CALLS.getLast();
        assertTrue(lastResCall.systemPrompt().contains("Research Analyst"));
        assertTrue(lastResCall.userAndAssistantTexts().stream().noneMatch(t -> t.contains("排查内存 OOM")));

        // 7c. Chinese employee name @技术调研分析师
        DINGTALK_LISTENER
                .get()
                .accept(dingTalkMsg("m-grp-cn", "staff-alice", "grp-sre-1", "2", "@技术调研分析师 评估新方案", "SRE War Room"));
        assertEquals(5, DINGTALK_REPLIES.size());
        assertTrue(DINGTALK_REPLIES.get(4).contains("技术调研分析师"));

        // 7d. Unknown @ghost-emp returns clear helpful error without invoking LLM
        int llmCallsBeforeUnknown = RECORDED_LLM_CALLS.size();
        DINGTALK_LISTENER
                .get()
                .accept(dingTalkMsg(
                        "m-grp-unknown", "staff-alice", "grp-sre-1", "2", "@ghost-emp 做件事", "SRE War Room"));
        assertEquals(6, DINGTALK_REPLIES.size());
        assertTrue(DINGTALK_REPLIES.get(5).contains("未找到"));
        assertTrue(DINGTALK_REPLIES.get(5).contains("ops-oncall"));
        assertEquals(llmCallsBeforeUnknown, RECORDED_LLM_CALLS.size());

        // 7e. Dedupe duplicate msgId
        DINGTALK_LISTENER
                .get()
                .accept(dingTalkMsg("m-grp-cn", "staff-alice", "grp-sre-1", "2", "@技术调研分析师 评估新方案", "SRE War Room"));
        assertEquals(6, DINGTALK_REPLIES.size());

        // 8. Proactive Digest -> IM Dispatch -> Reply Wakeup Same sessionId (DingTalk)
        Instant now = Instant.now();
        projectRepository.create(
                new ProjectRecord("proj-im-sre", aliceUserId, "Prod SRE", "", "", false, true, "{}", now, now));
        SignalSourceRecord src = new SignalSourceRecord(
                "src-im-1",
                aliceUserId,
                "proj-im-sre",
                "ops-oncall",
                "Prod Monitor",
                "rss",
                "https://alerts.example.com/rss",
                "{\"delivery_channel\":\"dingtalk\"}",
                null,
                true,
                null,
                null,
                now,
                now);
        signalSourceRepository.create(src);
        SignalEventRecord ev = new SignalEventRecord(
                "ev-im-oom-1",
                "src-im-1",
                "hash-oom-1",
                "CRITICAL_POD_OOM in checkout-svc",
                "https://alerts.example.com/inc/oom",
                "{\"pod\":\"checkout-svc-7d9\",\"memory\":\"99%\"}",
                null,
                "pending",
                "",
                null,
                "ops-oncall",
                null,
                now);
        signalEventRepository.insertIfAbsent(ev);

        RelevanceGateResult gateRes = relevanceGate.evaluateAndAct(src, ev);
        assertEquals("trigger", gateRes.decision());
        String proactiveSessionId = gateRes.sessionId();
        String digestId = gateRes.digestId();
        assertTrue(proactiveSessionId.startsWith("proactive:proj-im-sre:"));
        assertTrue(agentStateStore.exists(aliceUserId, proactiveSessionId));

        // Dispatch pending IM outbox via REST endpoint
        mockMvc.perform(post("/api/channels/digests/dispatch")
                        .header(HttpHeaders.AUTHORIZATION, "Bearer " + adminToken)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"limit\":20}"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.processed").value(1))
                .andExpect(jsonPath("$.sent").value(1))
                .andExpect(jsonPath("$.failed").value(0));

        assertEquals(7, DINGTALK_REPLIES.size());
        String pushedBriefing = DINGTALK_REPLIES.get(6);
        assertTrue(pushedBriefing.contains("Waker 主动简报"));
        assertTrue(pushedBriefing.contains("ops-oncall"));
        assertTrue(pushedBriefing.contains(digestId));
        assertEquals(
                "delivered", digestRepository.findById(digestId).orElseThrow().deliveryStatus());
        assertEquals("sent", outboxRepository.listPending(10).size() == 0 ? "sent" : "pending");
        String outboundDigestReceipt = DINGTALK_OUTBOX_RECEIPTS.getLast();

        // 8a. User replies directly in IM -> wakes up EXACT proactiveSessionId and inherits original briefing context!
        DINGTALK_LISTENER
                .get()
                .accept(dingTalkMsg(
                        "m-wakeup-1", "staff-alice", "grp-sre-1", "2", "帮我确认 checkout-svc-7d9 是否已重启？", "SRE War Room"));
        assertEquals(8, DINGTALK_REPLIES.size());
        assertTrue(DINGTALK_REPLIES.get(7).contains("Ops On-Call"));
        RecordedLlmCall wakeupCall1 = RECORDED_LLM_CALLS.getLast();
        assertEquals(PriorityLlmLimiter.Priority.FOREGROUND, wakeupCall1.priority());
        assertTrue(wakeupCall1.systemPrompt().contains("Ops On-Call"));
        // Verify original S09 briefing context is present in messages sent to HarnessAgent's Model!
        assertTrue(
                wakeupCall1.userAndAssistantTexts().stream()
                        .anyMatch(t -> t.contains("checkout-svc-7d9") || t.contains("Proactive Ops Briefing")),
                "Expected S09 briefing context in LLM history, got: " + wakeupCall1.userAndAssistantTexts());
        assertEquals(
                proactiveSessionId,
                bindingRepository
                        .findByChannelAndExternal("dingtalk", "grp-sre-1", "staff-alice")
                        .orElseThrow()
                        .sessionId());

        // 8b. Even after switching employee to @research-analyst, replying via replyToMessageId wakes up the EXACT
        // proactiveSessionId!
        DINGTALK_LISTENER
                .get()
                .accept(dingTalkMsg(
                        "m-switch-away",
                        "staff-alice",
                        "grp-sre-1",
                        "2",
                        "@research-analyst 调研一下同类框架",
                        "SRE War Room"));
        assertEquals(9, DINGTALK_REPLIES.size());
        assertEquals(
                "research-analyst",
                bindingRepository
                        .findByChannelAndExternal("dingtalk", "grp-sre-1", "staff-alice")
                        .orElseThrow()
                        .employeeId());

        dingTalkStreamChannel.onChatbotMessage(
                dingTalkMsg("m-wakeup-quote", "staff-alice", "grp-sre-1", "2", "执行第二步回滚方案", "SRE War Room"),
                outboundDigestReceipt);
        assertEquals(10, DINGTALK_REPLIES.size());
        assertTrue(DINGTALK_REPLIES.get(9).contains("Ops On-Call"));
        RecordedLlmCall wakeupQuoteCall = RECORDED_LLM_CALLS.getLast();
        assertTrue(wakeupQuoteCall.userAndAssistantTexts().stream().anyMatch(t -> t.contains("是否已重启")));
        assertEquals(
                proactiveSessionId,
                bindingRepository
                        .findByChannelAndExternal("dingtalk", "grp-sre-1", "staff-alice")
                        .orElseThrow()
                        .sessionId());

        // 9. WeChat QR Login -> Connect -> Proactive WeChat Dispatch -> Reply Wakeup Same sessionId
        MvcResult qrStart = mockMvc.perform(
                        post("/api/channels/wechat/qr-login").header(HttpHeaders.AUTHORIZATION, "Bearer " + adminToken))
                .andExpect(status().isOk())
                .andExpect(header().string(HttpHeaders.CACHE_CONTROL, containsString("no-store")))
                .andExpect(jsonPath("$.status").value("pending"))
                .andReturn();
        String qrSessionId = objectMapper
                .readTree(qrStart.getResponse().getContentAsString())
                .get("id")
                .asText();

        mockMvc.perform(post("/api/channels/wechat/qr-login/" + qrSessionId + "/poll")
                        .header(HttpHeaders.AUTHORIZATION, "Bearer " + adminToken))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.status").value("scanned"));

        mockMvc.perform(post("/api/channels/wechat/qr-login/" + qrSessionId + "/poll")
                        .header(HttpHeaders.AUTHORIZATION, "Bearer " + adminToken))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.status").value("confirmed"))
                .andExpect(jsonPath("$.provider.provider").value("wechat"))
                .andExpect(jsonPath("$.provider.configured").value(true))
                .andExpect(jsonPath("$.provider.credential_values.bot_token").value("********"));

        // Alice connects WeChat
        MvcResult wxConnectRes = mockMvc.perform(post("/api/channels/wechat/connect")
                        .header(HttpHeaders.AUTHORIZATION, "Bearer " + userToken)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{}"))
                .andExpect(status().isOk())
                .andReturn();
        String wxCode = objectMapper
                .readTree(wxConnectRes.getResponse().getContentAsString())
                .get("code")
                .asText();

        WECHAT_POLL_QUEUE.add(Map.of(
                "msg_id",
                "wx-connect-1",
                "from_user_id",
                "wx-alice-openid",
                "context_token",
                "wx-ctx-secret-1",
                "item_list",
                List.of(Map.of("type", 1, "text_item", Map.of("text", "/connect " + wxCode)))));
        wechatStreamChannel.pollOnce();
        assertEquals(1, WECHAT_REPLIES.size());
        assertTrue(WECHAT_REPLIES.get(0).text().contains("绑定成功"));

        // Verify /api/channels/connections never exposes context_token or session_webhook
        MvcResult connsRes = mockMvc.perform(
                        get("/api/channels/connections").header(HttpHeaders.AUTHORIZATION, "Bearer " + userToken))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.connections", hasSize(2)))
                .andReturn();
        String connsBody = connsRes.getResponse().getContentAsString();
        assertFalse(connsBody.contains("wx-ctx-secret-1"));
        assertFalse(connsBody.contains("session_webhook"));

        // Enqueue and dispatch WeChat proactive digest
        String wxSessionId = "proactive:proj-im-sre:wx-ev-1";
        ProactiveDigestRecord wxDigest = new ProactiveDigestRecord(
                "dig-wx-1",
                aliceUserId,
                "proj-im-sre",
                "research-analyst",
                null,
                wxSessionId,
                "Competitor Release Alert",
                "## Competitor Update\n\nCompetitor launched v3.0.",
                "normal",
                "wechat",
                "pending",
                null,
                now,
                now);
        digestRepository.create(wxDigest);
        outboxRepository.enqueueIfAbsent(new NotificationOutboxRecord(
                NotificationOutboxRepository.deterministicId("digest", "dig-wx-1", "wechat"),
                aliceUserId,
                null,
                "wechat",
                "{\"digest_id\":\"dig-wx-1\",\"session_id\":\""
                        + wxSessionId
                        + "\",\"employee_id\":\"research-analyst\",\"title\":\"Competitor Release Alert\",\"urgency\":\"normal\",\"summary_markdown\":\"## Competitor Update\\n\\nCompetitor launched v3.0.\"}",
                "pending",
                0,
                null,
                now,
                now));

        mockMvc.perform(post("/api/channels/digests/dispatch")
                        .header(HttpHeaders.AUTHORIZATION, "Bearer " + userToken)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"digest_id\":\"dig-wx-1\"}"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.delivered").value(true))
                .andExpect(jsonPath("$.session_id").value(wxSessionId));

        assertEquals(2, WECHAT_REPLIES.size());
        assertTrue(WECHAT_REPLIES.get(1).text().contains("Competitor Update"));

        // User replies in WeChat -> wakes up wxSessionId & research-analyst with briefing history!
        WECHAT_POLL_QUEUE.add(Map.of(
                "msg_id",
                "wx-followup-1",
                "from_user_id",
                "wx-alice-openid",
                "context_token",
                "wx-ctx-secret-2",
                "item_list",
                List.of(Map.of("type", 1, "text_item", Map.of("text", "请对比 v3.0 与我们的差异")))));
        wechatStreamChannel.pollOnce();
        assertEquals(3, WECHAT_REPLIES.size());
        assertTrue(WECHAT_REPLIES.get(2).text().contains("Research Analyst"));
        assertTrue(RECORDED_LLM_CALLS.getLast().userAndAssistantTexts().stream()
                .anyMatch(t -> t.contains("Competitor launched v3.0")));

        // 9b. Test slash commands (/employees, /status, /models, /new, /help) and disabled employee handling
        employeeRegistry.save(DigitalEmployeeProfile.builder()
                .employeeId("disabled-worker")
                .name("Disabled Worker")
                .role("Disabled")
                .enabled(false)
                .build());
        DINGTALK_LISTENER
                .get()
                .accept(dingTalkMsg("m-cmd-emps", "staff-alice", "grp-sre-1", "2", "@bot /employees", "SRE War Room"));
        assertTrue(DINGTALK_REPLIES.getLast().contains("ops-oncall"));
        assertTrue(DINGTALK_REPLIES.getLast().contains("research-analyst"));

        DINGTALK_LISTENER
                .get()
                .accept(dingTalkMsg("m-cmd-status", "staff-alice", "grp-sre-1", "2", "/status", "SRE War Room"));
        assertTrue(DINGTALK_REPLIES.getLast().contains("渠道状态正常"));

        DINGTALK_LISTENER
                .get()
                .accept(dingTalkMsg("m-cmd-models", "staff-alice", "grp-sre-1", "2", "/models", "SRE War Room"));
        assertTrue(DINGTALK_REPLIES.getLast().contains("当前可用模型"));

        DINGTALK_LISTENER
                .get()
                .accept(dingTalkMsg(
                        "m-cmd-disabled", "staff-alice", "grp-sre-1", "2", "@disabled-worker 干活", "SRE War Room"));
        assertTrue(DINGTALK_REPLIES.getLast().contains("已停用"));

        DINGTALK_LISTENER
                .get()
                .accept(dingTalkMsg("m-cmd-new", "staff-alice", "grp-sre-1", "2", "@ops-oncall /new", "SRE War Room"));
        assertTrue(DINGTALK_REPLIES.getLast().contains("已为您开启新会话"));
        assertEquals(
                "ops-oncall",
                bindingRepository
                        .findByChannelAndExternal("dingtalk", "grp-sre-1", "staff-alice")
                        .orElseThrow()
                        .employeeId());

        // 10. Status, Restart, Disconnect, Delete runtime-config
        mockMvc.perform(get("/api/channels").header(HttpHeaders.AUTHORIZATION, "Bearer " + adminToken))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.service_running").value(true))
                .andExpect(jsonPath("$.channels.dingtalk.running").value(true))
                .andExpect(jsonPath("$.channels.wechat.running").value(true));

        mockMvc.perform(post("/api/channels/dingtalk/restart")
                        .header(HttpHeaders.AUTHORIZATION, "Bearer " + adminToken))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.success").value(true));

        String firstConnId = objectMapper
                .readTree(connsBody)
                .get("connections")
                .get(0)
                .get("id")
                .asText();
        mockMvc.perform(delete("/api/channels/connections/" + firstConnId)
                        .header(HttpHeaders.AUTHORIZATION, "Bearer " + userToken))
                .andExpect(status().isNoContent());

        mockMvc.perform(delete("/api/channels/dingtalk/runtime-config")
                        .header(HttpHeaders.AUTHORIZATION, "Bearer " + adminToken))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.configured").value(false));
    }

    @Test
    void registersInMemoryChannelBeansWhenNoJdbcTemplateIsConfigured() {
        InMemoryDigitalEmployeeRegistry reg = new InMemoryDigitalEmployeeRegistry();
        WakerRuntimeProperties props = new WakerRuntimeProperties(".waker-test", "test-model", 2);
        PriorityLlmLimiter limiter = new PriorityLlmLimiter(2);
        LlmMetricsRecorder recorder = LlmMetricsRecorder.noop(limiter);
        InMemoryAgentStateStore stateStore = new InMemoryAgentStateStore();
        AgentScopeStudioLifecycle studio = new AgentScopeStudioLifecycle(
                new WakerRuntimeProperties.StudioProperties(false, null, null, null, null, 1, 1));
        WakerLlmModelFactory mf = modelName -> null;
        DigitalEmployeeAgentFactory agentFactory = new DigitalEmployeeAgentFactory(reg, mf, props, stateStore, studio);

        new ApplicationContextRunner()
                .withBean(DigitalEmployeeRegistry.class, () -> reg)
                .withBean(WakerRuntimeProperties.class, () -> props)
                .withBean(PriorityLlmLimiter.class, () -> limiter)
                .withBean(LlmMetricsRecorder.class, () -> recorder)
                .withBean(AgentStateStore.class, () -> stateStore)
                .withBean(AgentScopeStudioLifecycle.class, () -> studio)
                .withBean(WakerLlmModelFactory.class, () -> mf)
                .withBean(DigitalEmployeeAgentFactory.class, () -> agentFactory)
                .withBean(NotificationOutboxRepository.class, InMemoryNotificationOutboxRepository::new)
                .withBean(ProactiveDigestRepository.class, InMemoryProactiveDigestRepository::new)
                .withUserConfiguration(ChannelsConfiguration.class)
                .run(ctx -> {
                    assertInstanceOf(
                            InMemoryChannelThreadBindingRepository.class,
                            ctx.getBean(ChannelThreadBindingRepository.class));
                    assertInstanceOf(
                            InMemoryChannelConnectionRepository.class, ctx.getBean(ChannelConnectionRepository.class));
                    assertInstanceOf(
                            InMemoryChannelConnectCodeRepository.class,
                            ctx.getBean(ChannelConnectCodeRepository.class));
                    assertInstanceOf(
                            InMemoryChannelRuntimeConfigRepository.class,
                            ctx.getBean(ChannelRuntimeConfigRepository.class));
                    assertInstanceOf(ProactiveImDispatcher.class, ctx.getBean(ProactiveImDispatcher.class));
                    assertInstanceOf(ChannelGatewayService.class, ctx.getBean(ChannelGatewayService.class));
                });
    }

    private String initializeAdmin(String username, String password) throws Exception {
        MvcResult res = mockMvc.perform(post("/api/auth/initialize")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"username\":\""
                                + username
                                + "\",\"email\":\""
                                + username
                                + "@local\",\"password\":\""
                                + password
                                + "\"}"))
                .andExpect(status().isOk())
                .andReturn();
        return objectMapper
                .readTree(res.getResponse().getContentAsString())
                .get("access_token")
                .asText();
    }

    private static ChatbotMessage dingTalkMsg(
            String msgId, String staffId, String chatId, String convType, String text, String title) {
        ChatbotMessage msg = new ChatbotMessage();
        msg.setMsgId(msgId);
        msg.setSenderStaffId(staffId);
        msg.setSenderNick("Alice");
        msg.setConversationId(chatId);
        msg.setConversationType(convType);
        msg.setConversationTitle(title);
        msg.setSessionWebhook("https://oapi.dingtalk.com/robot/sendBySession?session=mock");
        MessageContent mc = new MessageContent();
        mc.setContent(text);
        msg.setText(mc);
        return msg;
    }

    @TestConfiguration
    static class StubChannelsTestConfig {

        @Bean
        @Primary
        DingTalkStreamTransport stubDingTalkStreamTransport() {
            return new DingTalkStreamTransport() {
                private volatile boolean connected;

                @Override
                public void start(String clientId, String clientSecret, Consumer<ChatbotMessage> onMessage) {
                    this.connected = true;
                    DINGTALK_LISTENER.set(onMessage);
                }

                @Override
                public void stop() {
                    this.connected = false;
                }

                @Override
                public boolean isConnected() {
                    return connected;
                }

                @Override
                public void sendWebhookMarkdown(String sessionWebhook, String title, String markdownText) {
                    sendWebhookMarkdownWithReceipt(sessionWebhook, title, markdownText);
                }

                @Override
                public String sendWebhookMarkdownWithReceipt(String sessionWebhook, String title, String markdownText) {
                    DINGTALK_REPLIES.add(markdownText);
                    String receipt = "dt-msg-" + DINGTALK_OUTBOX_SEQ.getAndIncrement();
                    DINGTALK_OUTBOX_RECEIPTS.add(receipt);
                    return receipt;
                }
            };
        }

        @Bean
        @Primary
        WechatApiClient stubWechatApiClient() {
            return new WechatApiClient() {
                private int qrPolls;

                @Override
                public Map<String, Object> requestLoginQrCode(String baseUrl) {
                    qrPolls = 0;
                    return Map.of("qrcode", "wx-qr-it-1", "qrcode_img_content", "https://weixin.qq.com/qr/it1");
                }

                @Override
                public Map<String, Object> requestLoginStatus(
                        String baseUrl, String qrcode, String verifyCode, Duration timeout) {
                    qrPolls++;
                    if (qrPolls == 1) {
                        return Map.of("status", "scanned");
                    }
                    return Map.of(
                            "status",
                            "confirmed",
                            "bot_token",
                            "wx-bot-it-secret",
                            "baseurl",
                            "https://ilinkai.weixin.qq.com");
                }

                @Override
                public Map<String, Object> getUpdates(String baseUrl, String botToken, String cursor, Duration timeout)
                        throws InterruptedException {
                    if (!WECHAT_POLL_QUEUE.isEmpty()) {
                        Map<String, Object> msg = WECHAT_POLL_QUEUE.remove(0);
                        return Map.of("get_updates_buf", "cur-next", "msgs", List.of(msg));
                    }
                    Thread.sleep(200L);
                    return Map.of("get_updates_buf", "cur-idle", "msgs", List.of());
                }

                @Override
                public void sendTextMessage(
                        String baseUrl, String botToken, String toUserId, String contextToken, String text) {
                    WECHAT_REPLIES.add(new SentWechatReply(toUserId, contextToken, text));
                }
            };
        }

        @Bean
        @Primary
        WakerLlmModelFactory stubChannelsLlmModelFactory(
                WakerRuntimeProperties properties, PriorityLlmLimiter limiter, LlmMetricsRecorder metricsRecorder) {
            return modelName -> {
                String resolved = (modelName == null || modelName.isBlank()) ? properties.defaultModel() : modelName;
                Model delegate = new Model() {
                    @Override
                    public Flux<ChatResponse> stream(
                            List<Msg> messages, List<ToolSchema> tools, GenerateOptions options) {
                        return Flux.deferContextual(ctxView -> {
                            PriorityLlmLimiter.Priority priority = LlmPriorityContext.resolve(ctxView);
                            String sysPrompt = messages.stream()
                                    .filter(m -> m.getRole() == MsgRole.SYSTEM)
                                    .map(Msg::getTextContent)
                                    .findFirst()
                                    .orElse("");
                            List<String> conversationTexts = messages.stream()
                                    .filter(m -> m.getRole() != MsgRole.SYSTEM)
                                    .map(Msg::getTextContent)
                                    .toList();
                            RECORDED_LLM_CALLS.add(new RecordedLlmCall(priority, sysPrompt, conversationTexts));

                            String lastUser = conversationTexts.isEmpty() ? "" : conversationTexts.getLast();
                            String reply;
                            if (lastUser.contains("actionable Markdown briefing")) {
                                reply =
                                        "## Proactive Ops Briefing\n\n- **Pod**: checkout-svc-7d9\n- **Step 1**: Check memory dump\n- **Step 2**: Safe rollback";
                            } else if (lastUser.contains("CRITICAL_POD_OOM")) {
                                reply =
                                        "{\"score\": 0.94, \"decision\": \"trigger\", \"urgency\": \"high\", \"reason\": \"Pod OOM alert\"}";
                            } else {
                                reply = "Handled (" + extractIdentity(sysPrompt) + "): " + lastUser;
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

        @Bean
        @Primary
        RelevanceGate testRelevanceGate(
                SignalEventRepository eventRepository,
                ProactiveDigestRepository digestRepository,
                NotificationOutboxRepository outboxRepository,
                WakerLlmModelFactory modelFactory,
                DigitalEmployeeAgentFactory agentFactory,
                AgentStateStore agentStateStore,
                DailyBackgroundBudget budget,
                WakerRuntimeProperties properties) {
            return new RelevanceGate(
                    eventRepository,
                    digestRepository,
                    outboxRepository,
                    modelFactory,
                    agentFactory,
                    agentStateStore,
                    budget,
                    0.65,
                    100,
                    properties.defaultModel(),
                    java.time.Clock.systemUTC());
        }

        private static String extractIdentity(String sysPrompt) {
            if (sysPrompt.contains("Ops On-Call")) {
                return "ops-oncall";
            }
            if (sysPrompt.contains("Research Analyst")) {
                return "research-analyst";
            }
            if (sysPrompt.contains("技术调研分析师")) {
                return "cn-researcher";
            }
            return "general-assistant";
        }
    }
}
