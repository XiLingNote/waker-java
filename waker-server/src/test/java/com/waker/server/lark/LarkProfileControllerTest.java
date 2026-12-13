package com.waker.server.lark;

import static org.hamcrest.Matchers.hasSize;
import static org.hamcrest.Matchers.is;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.put;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.waker.runtime.employee.InMemoryDigitalEmployeeRegistry;
import com.waker.server.auth.AuthContext;
import com.waker.server.auth.AuthenticatedUser;
import com.waker.storage.lark.InMemoryLarkAutoReplyLogRepository;
import com.waker.storage.lark.InMemoryLarkAutoReplySettingsRepository;
import com.waker.storage.lark.LarkAutoReplyLogRecord;
import com.waker.storage.lark.LarkAutoReplySettingsRecord;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.List;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.support.StaticListableBeanFactory;
import org.springframework.http.MediaType;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;

class LarkProfileControllerTest {

    private MockMvc mockMvc;
    private InMemoryLarkAutoReplySettingsRepository settingsRepo;
    private InMemoryLarkAutoReplyLogRepository logRepo;
    private LarkPersonalAssistantServiceTest.StubLarkCliExecutor cli;
    private LarkPersonalAssistantService assistantService;
    private LarkAuthManager authManager;

    @BeforeEach
    void setUp() {
        settingsRepo = new InMemoryLarkAutoReplySettingsRepository();
        logRepo = new InMemoryLarkAutoReplyLogRepository();
        cli = new LarkPersonalAssistantServiceTest.StubLarkCliExecutor();
        cli.binaryInstalled = false; // Avoid spawning background poller threads in controller unit test
        cli.feishuAppConfigured = true;
        authManager = new LarkAuthManager(cli);
        Clock fixedClock = Clock.fixed(Instant.parse("2026-12-13T04:00:00Z"), ZoneOffset.UTC);
        assistantService = new LarkPersonalAssistantService(
                settingsRepo,
                logRepo,
                cli,
                authManager,
                new InMemoryDigitalEmployeeRegistry(),
                (uid, settings, emp, msg) -> "自动草稿：" + msg.content(),
                fixedClock);

        StaticListableBeanFactory bf = new StaticListableBeanFactory();
        bf.addBean("larkCliExecutor", cli);
        bf.addBean("larkAuthManager", authManager);
        bf.addBean("larkPersonalAssistantService", assistantService);

        ObjectProvider<LarkCliExecutor> cliProvider = bf.getBeanProvider(LarkCliExecutor.class);
        ObjectProvider<LarkAuthManager> authProvider = bf.getBeanProvider(LarkAuthManager.class);
        ObjectProvider<LarkPersonalAssistantService> svcProvider =
                bf.getBeanProvider(LarkPersonalAssistantService.class);

        LarkProfileController controller = new LarkProfileController(cliProvider, authProvider, svcProvider);
        mockMvc = MockMvcBuilders.standaloneSetup(controller).build();
        AuthContext.set(new AuthenticatedUser("u-alice", "alice", "user", "jwt", List.of()));
    }

    @AfterEach
    void tearDown() {
        AuthContext.clear();
        assistantService.close();
        authManager.close();
    }

    @Test
    void shouldExposeStatusSettingsLogsSendAndDiscardEndpoints() throws Exception {
        Instant now = Instant.parse("2026-12-13T04:00:00Z");
        logRepo.createIfAbsent(new LarkAutoReplyLogRecord(
                "lrkr_draft_1",
                "u-alice",
                "om_1",
                "oc_chat_1",
                "om_1",
                "ou_zhang",
                "张三",
                "周报模板发我一下",
                "好的，稍后发你周报模板。",
                LarkAutoReplyLogRecord.STATUS_DRAFT,
                "已生成回复草稿",
                now,
                now));
        logRepo.createIfAbsent(new LarkAutoReplyLogRecord(
                "lrkr_draft_2",
                "u-alice",
                "om_2",
                "oc_chat_2",
                "om_2",
                "ou_li",
                "李四",
                "午饭吃什么？",
                "一楼食堂见。",
                LarkAutoReplyLogRecord.STATUS_DRAFT,
                "已生成回复草稿",
                now.plusSeconds(10),
                now.plusSeconds(10)));

        // 1. GET /api/lark/status
        mockMvc.perform(get("/api/lark/status"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.user_id", is("u-alice")))
                .andExpect(jsonPath("$.lark_installed", is(false)))
                .andExpect(jsonPath("$.feishu_app_configured", is(true)))
                .andExpect(jsonPath("$.profile_app_configured", is(true)))
                .andExpect(jsonPath("$.pending_drafts", is(2)))
                .andExpect(jsonPath("$.runtime.running", is(false)));

        // 2. PUT & GET /api/lark/assistant/settings
        String updateBody =
                """
                {
                  "enabled": false,
                  "mode": "whitelist_auto",
                  "watch_chat_ids": "oc_chat_1, oc_chat_2",
                  "poll_interval_seconds": 15,
                  "allowed_chat_ids": "oc_chat_1",
                  "allowed_sender_ids": "ou_zhang",
                  "custom_prompt": "简短礼貌回复",
                  "reply_suffix": "-- 飞书助理",
                  "max_daily_replies": 30
                }
                """;
        mockMvc.perform(put("/api/lark/assistant/settings")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(updateBody))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.mode", is(LarkAutoReplySettingsRecord.MODE_WHITELIST_AUTO)))
                .andExpect(jsonPath("$.watch_chat_ids", is("oc_chat_1,oc_chat_2")))
                .andExpect(jsonPath("$.poll_interval_seconds", is(15)))
                .andExpect(jsonPath("$.allowed_chat_ids", is("oc_chat_1")))
                .andExpect(jsonPath("$.reply_suffix", is("-- 飞书助理")))
                .andExpect(jsonPath("$.max_daily_replies", is(30)));

        mockMvc.perform(get("/api/lark/assistant/settings"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.mode", is("whitelist_auto")))
                .andExpect(jsonPath("$.poll_interval_seconds", is(15)));

        // 3. GET /api/lark/assistant/logs with status & q filter
        mockMvc.perform(get("/api/lark/assistant/logs").param("status", "draft").param("q", "周报"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.total", is(1)))
                .andExpect(jsonPath("$.pending_drafts", is(2)))
                .andExpect(jsonPath("$.logs", hasSize(1)))
                .andExpect(jsonPath("$.logs[0].id", is("lrkr_draft_1")));

        // 4. POST /api/lark/assistant/logs/{logId}/send
        mockMvc.perform(post("/api/lark/assistant/logs/lrkr_draft_1/send")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"reply_text\":\"已发送最新周报模板，请查收。\"}"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.id", is("lrkr_draft_1")))
                .andExpect(jsonPath("$.status", is(LarkAutoReplyLogRecord.STATUS_SENT)))
                .andExpect(jsonPath("$.reply_text", is("已发送最新周报模板，请查收。")));

        // 5. POST /api/lark/assistant/logs/{logId}/discard
        mockMvc.perform(post("/api/lark/assistant/logs/lrkr_draft_2/discard"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.id", is("lrkr_draft_2")))
                .andExpect(jsonPath("$.status", is(LarkAutoReplyLogRecord.STATUS_DISCARDED)));

        // 6. Verify pending_drafts is now 0
        mockMvc.perform(get("/api/lark/status"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.pending_drafts", is(0)));
    }
}
