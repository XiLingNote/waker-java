package com.waker.server.dws;

import static org.hamcrest.Matchers.hasSize;
import static org.hamcrest.Matchers.is;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.put;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.waker.runtime.employee.InMemoryDigitalEmployeeRegistry;
import com.waker.sandbox.DwsUserProfileEnvProvider;
import com.waker.server.auth.AuthContext;
import com.waker.server.auth.AuthenticatedUser;
import com.waker.storage.dws.DwsAutoReplyLogRecord;
import com.waker.storage.dws.InMemoryDwsAutoReplyLogRepository;
import com.waker.storage.dws.InMemoryDwsAutoReplySettingsRepository;
import java.nio.file.Path;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.List;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.support.StaticListableBeanFactory;
import org.springframework.http.MediaType;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;

class DwsProfileControllerTest {

    @TempDir
    Path tempDir;

    private MockMvc mockMvc;
    private InMemoryDwsAutoReplySettingsRepository settingsRepo;
    private InMemoryDwsAutoReplyLogRepository logRepo;
    private DwsPersonalAssistantService assistantService;
    private DwsDeviceLoginManager loginManager;

    @BeforeEach
    void setUp() {
        settingsRepo = new InMemoryDwsAutoReplySettingsRepository();
        logRepo = new InMemoryDwsAutoReplyLogRepository();
        DwsCliExecutor cli = new DwsCliExecutor() {
            @Override
            public boolean isAvailable() {
                return false;
            }

            @Override
            public CommandOutcome exec(String userId, List<String> args, Duration timeout) {
                return new CommandOutcome(0, "{\"ok\":true}", "", false);
            }

            @Override
            public Process startLongRunning(String userId, List<String> args) {
                throw new UnsupportedOperationException("Not used");
            }
        };
        loginManager = new DwsDeviceLoginManager(cli);
        Clock fixedClock = Clock.fixed(Instant.parse("2026-12-13T04:00:00Z"), ZoneOffset.UTC);
        assistantService = new DwsPersonalAssistantService(
                settingsRepo,
                logRepo,
                cli,
                new InMemoryDigitalEmployeeRegistry(),
                (uid, settings, emp, ev) -> "自动草稿：" + ev.content(),
                fixedClock);
        DwsUserProfileEnvProvider envProvider = new DwsUserProfileEnvProvider(tempDir);

        StaticListableBeanFactory bf = new StaticListableBeanFactory();
        bf.addBean("envProvider", envProvider);
        bf.addBean("loginManager", loginManager);
        bf.addBean("assistantService", assistantService);

        ObjectProvider<DwsUserProfileEnvProvider> envProviderRef = bf.getBeanProvider(DwsUserProfileEnvProvider.class);
        ObjectProvider<DwsDeviceLoginManager> loginProviderRef = bf.getBeanProvider(DwsDeviceLoginManager.class);
        ObjectProvider<DwsPersonalAssistantService> svcProviderRef =
                bf.getBeanProvider(DwsPersonalAssistantService.class);

        DwsProfileController controller = new DwsProfileController(envProviderRef, loginProviderRef, svcProviderRef);
        mockMvc = MockMvcBuilders.standaloneSetup(controller).build();
        AuthContext.set(new AuthenticatedUser("u-alice", "alice", "user", "jwt", List.of()));
    }

    @AfterEach
    void tearDown() {
        AuthContext.clear();
        assistantService.close();
        loginManager.close();
    }

    @Test
    void shouldExposePendingDraftsFilteredLogsAndStartStopEndpoints() throws Exception {
        Instant now = Instant.parse("2026-12-13T04:00:00Z");
        logRepo.createIfAbsent(new DwsAutoReplyLogRecord(
                "dwsr_1",
                "u-alice",
                "ev-1",
                "direct",
                "cid-1",
                "odid-zhang",
                "张三",
                "部署窗口确定了吗？",
                "预计今晚 22:00 开始。",
                DwsAutoReplyLogRecord.STATUS_DRAFT,
                "等待人工确认",
                now,
                now));
        logRepo.createIfAbsent(new DwsAutoReplyLogRecord(
                "dwsr_2",
                "u-alice",
                "ev-2",
                "at_me",
                "cid-2",
                "odid-li",
                "李四",
                "@alice 周五聚餐去哪",
                "我都可以。",
                DwsAutoReplyLogRecord.STATUS_DRAFT,
                "等待人工确认",
                now.plusSeconds(10),
                now.plusSeconds(10)));

        mockMvc.perform(get("/api/dws/status"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.user_id", is("u-alice")))
                .andExpect(jsonPath("$.pending_drafts", is(2)));

        mockMvc.perform(put("/api/dws/auto-reply/settings")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"enabled\":false,\"mode\":\"draft\",\"scope\":\"both\"}"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.scope", is("both")));

        mockMvc.perform(post("/api/dws/auto-reply/start"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.running", is(false)))
                .andExpect(jsonPath("$.state", is("error")));

        mockMvc.perform(post("/api/dws/auto-reply/stop"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.state", is("stopped")));

        mockMvc.perform(get("/api/dws/auto-reply/logs").param("status", "draft").param("q", "部署窗口"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.total", is(1)))
                .andExpect(jsonPath("$.pending_drafts", is(2)))
                .andExpect(jsonPath("$.logs", hasSize(1)))
                .andExpect(jsonPath("$.logs[0].id", is("dwsr_1")));

        mockMvc.perform(post("/api/dws/auto-reply/logs/dwsr_1/send")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"reply_text\":\"已确认今晚 22:00 发布。\"}"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.status", is(DwsAutoReplyLogRecord.STATUS_SENT)))
                .andExpect(jsonPath("$.reply_text", is("已确认今晚 22:00 发布。")));

        mockMvc.perform(post("/api/dws/auto-reply/logs/dwsr_2/discard"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.status", is(DwsAutoReplyLogRecord.STATUS_DISCARDED)));

        mockMvc.perform(get("/api/dws/status"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.pending_drafts", is(0)));
    }
}
