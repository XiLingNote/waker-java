package com.waker.server.lark;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.waker.common.error.ErrorCode;
import com.waker.common.error.WakerException;
import com.waker.runtime.employee.InMemoryDigitalEmployeeRegistry;
import com.waker.server.channel.ChannelsProperties;
import com.waker.storage.channel.InMemoryChannelRuntimeConfigRepository;
import com.waker.storage.lark.InMemoryLarkAutoReplyLogRepository;
import com.waker.storage.lark.InMemoryLarkAutoReplySettingsRepository;
import com.waker.storage.lark.LarkAutoReplyLogRecord;
import com.waker.storage.lark.LarkAutoReplySettingsRecord;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArrayList;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class LarkPersonalAssistantServiceTest {

    @Test
    void shouldPollIncrementallySkipSelfAndSupportDraftSendAndDiscard() {
        InMemoryLarkAutoReplySettingsRepository settingsRepo = new InMemoryLarkAutoReplySettingsRepository();
        InMemoryLarkAutoReplyLogRepository logRepo = new InMemoryLarkAutoReplyLogRepository();
        StubLarkCliExecutor cli = new StubLarkCliExecutor();
        Clock fixedClock = Clock.fixed(Instant.parse("2026-12-13T04:00:00Z"), ZoneOffset.UTC);

        try (LarkPersonalAssistantService service = new LarkPersonalAssistantService(
                settingsRepo,
                logRepo,
                cli,
                null,
                new InMemoryDigitalEmployeeRegistry(),
                (uid, settings, emp, msg) -> "收到，我稍后处理：" + msg.content(),
                fixedClock)) {

            service.registerSelfOpenId("u-alice", "ou_self_alice");
            settingsRepo.save(new LarkAutoReplySettingsRecord(
                    "u-alice",
                    true,
                    LarkAutoReplySettingsRecord.MODE_DRAFT_APPROVAL,
                    null,
                    "oc_chat_1",
                    20,
                    "",
                    "",
                    List.of(),
                    "开会中，简短礼貌回复",
                    "-- AI 代拟",
                    50,
                    0,
                    0,
                    fixedClock.instant(),
                    fixedClock.instant()));

            cli.chatMessagesByChatId.put(
                    "oc_chat_1",
                    """
                    {
                      "data": {
                        "items": [
                          {
                            "message_id": "om_self_1",
                            "chat_id": "oc_chat_1",
                            "create_time": "1797134401000",
                            "sender": {"open_id": "ou_self_alice", "name": "Alice", "sender_type": "user"},
                            "body": {"content": "{\\"text\\":\\"这是我自己发的消息\\"}"}
                          },
                          {
                            "message_id": "om_101",
                            "chat_id": "oc_chat_1",
                            "create_time": "1797134402000",
                            "sender": {"open_id": "ou_zhang", "name": "张三", "sender_type": "user"},
                            "body": {"content": "{\\"text\\":\\"下午三点评审会能参加吗？\\"}"}
                          },
                          {
                            "message_id": "om_102",
                            "chat_id": "oc_chat_1",
                            "create_time": "1797134403000",
                            "sender": {"open_id": "ou_li", "name": "李四", "sender_type": "user"},
                            "body": {"content": "{\\"text\\":\\"发版文档更新了吗？\\"}"}
                          }
                        ]
                      }
                    }
                    """);

            List<LarkAutoReplyLogRecord> firstPoll = service.pollOnceForUser("u-alice");
            assertEquals(2, firstPoll.size(), "Self message must be skipped; 2 external messages drafted");
            assertEquals(2L, service.countPendingDrafts("u-alice"));

            LarkAutoReplyLogRecord draft1 = firstPoll.get(0);
            assertEquals(LarkAutoReplyLogRecord.STATUS_DRAFT, draft1.status());
            assertTrue(draft1.replyText().contains("下午三点评审会能参加吗？"));
            assertTrue(draft1.replyText().endsWith("-- AI 代拟"));
            assertTrue(
                    cli.executedArgs.stream().noneMatch(args -> args.contains("+messages-reply")),
                    "draft_approval mode must not auto-send");

            // Second poll with same messages + one older message -> strictly deduplicated
            cli.chatMessagesByChatId.put(
                    "oc_chat_1",
                    """
                    {
                      "items": [
                        {
                          "message_id": "om_old_099",
                          "chat_id": "oc_chat_1",
                          "create_time": "1797134300000",
                          "sender": {"open_id": "ou_zhang", "name": "张三"},
                          "text": "历史旧消息"
                        },
                        {
                          "message_id": "om_101",
                          "chat_id": "oc_chat_1",
                          "create_time": "1797134402000",
                          "sender": {"open_id": "ou_zhang", "name": "张三"},
                          "text": "下午三点评审会能参加吗？"
                        }
                      ]
                    }
                    """);
            assertTrue(service.pollOnceForUser("u-alice").isEmpty(), "Duplicate & older messages must be ignored");

            // Confirm and send edited draft1 -> invokes im +messages-reply --as user --message-id om_101
            LarkAutoReplyLogRecord sent = service.sendDraft("u-alice", draft1.id(), "准时参加，已同步日程。");
            assertEquals(LarkAutoReplyLogRecord.STATUS_SENT, sent.status());
            assertEquals("准时参加，已同步日程。", sent.replyText());
            List<String> replyCmd = cli.executedArgs.stream()
                    .filter(args -> args.contains("+messages-reply"))
                    .findFirst()
                    .orElseThrow();
            assertTrue(replyCmd.contains("--as"));
            assertTrue(replyCmd.contains("user"));
            assertTrue(replyCmd.contains("--message-id"));
            assertTrue(replyCmd.contains("om_101"));

            // Duplicate send must fail with CONFLICT
            WakerException conflict =
                    assertThrows(WakerException.class, () -> service.sendDraft("u-alice", draft1.id(), "重复发送"));
            assertEquals(ErrorCode.CONFLICT, conflict.errorCode());

            // Discard draft2
            LarkAutoReplyLogRecord draft2 = firstPoll.get(1);
            LarkAutoReplyLogRecord discarded = service.discardDraft("u-alice", draft2.id());
            assertEquals(LarkAutoReplyLogRecord.STATUS_DISCARDED, discarded.status());
            assertEquals(0L, service.countPendingDrafts("u-alice"));

            // Filter logs by status and keyword query
            assertEquals(1, service.listLogs("u-alice", "sent", null, 20).size());
            assertEquals(1, service.listLogs("u-alice", "discarded", null, 20).size());
            assertEquals(1, service.listLogs("u-alice", null, "发版文档", 20).size());
            assertEquals(0, service.listLogs("u-alice", "sent", "发版文档", 20).size());
        }
    }

    @Test
    void shouldHandleWhitelistAutoFullAutoFallbackAndDailyQuotaLimit() {
        InMemoryLarkAutoReplySettingsRepository settingsRepo = new InMemoryLarkAutoReplySettingsRepository();
        InMemoryLarkAutoReplyLogRepository logRepo = new InMemoryLarkAutoReplyLogRepository();
        StubLarkCliExecutor cli = new StubLarkCliExecutor();
        Clock fixedClock = Clock.fixed(Instant.parse("2026-12-13T04:00:00Z"), ZoneOffset.UTC);

        try (LarkPersonalAssistantService service = new LarkPersonalAssistantService(
                settingsRepo,
                logRepo,
                cli,
                null,
                new InMemoryDigitalEmployeeRegistry(),
                (uid, settings, emp, msg) -> "好的，收到。",
                fixedClock)) {

            LarkAutoReplySettingsRecord settings = settingsRepo.save(new LarkAutoReplySettingsRecord(
                    "u-bob",
                    true,
                    LarkAutoReplySettingsRecord.MODE_WHITELIST_AUTO,
                    null,
                    "oc_vip,oc_general",
                    15,
                    "oc_vip",
                    "ou_boss",
                    List.of(),
                    "",
                    "",
                    2, // max 2 replies per day
                    0,
                    0,
                    fixedClock.instant(),
                    fixedClock.instant()));

            // 1. Whitelisted chat -> auto reply via +messages-reply
            LarkAutoReplyLogRecord r1 = service.handleIncomingMessage(
                            "u-bob",
                            new LarkPersonalAssistantService.IncomingLarkMessage(
                                    "om_vip_1", "oc_vip", "ou_other", "同事A", "user", false, "VIP群问题", 1797134405000L),
                            settings)
                    .orElseThrow();
            assertEquals(LarkAutoReplyLogRecord.STATUS_SENT, r1.status());

            // 2. Non-whitelisted chat & non-whitelisted sender -> saved as draft
            LarkAutoReplyLogRecord r2 = service.handleIncomingMessage(
                            "u-bob",
                            new LarkPersonalAssistantService.IncomingLarkMessage(
                                    "om_gen_1",
                                    "oc_general",
                                    "ou_stranger",
                                    "陌生人",
                                    "user",
                                    false,
                                    "普通群消息",
                                    1797134406000L),
                            settings)
                    .orElseThrow();
            assertEquals(LarkAutoReplyLogRecord.STATUS_DRAFT, r2.status());

            // 3. Whitelisted sender without messageId -> fallback to +messages-send --chat-id
            LarkAutoReplyLogRecord r3 = service.handleIncomingMessage(
                            "u-bob",
                            new LarkPersonalAssistantService.IncomingLarkMessage(
                                    "", "oc_general", "ou_boss", "老板", "user", false, "看下进度", 1797134407000L),
                            settings)
                    .orElseThrow();
            assertEquals(LarkAutoReplyLogRecord.STATUS_SENT, r3.status());
            assertTrue(cli.executedArgs.stream()
                    .anyMatch(args -> args.contains("+messages-send") && args.contains("oc_general")));

            // 4. Third message after 2 sent today -> blocked by maxDailyReplies
            LarkAutoReplyLogRecord r4 = service.handleIncomingMessage(
                            "u-bob",
                            new LarkPersonalAssistantService.IncomingLarkMessage(
                                    "om_vip_2", "oc_vip", "ou_boss", "老板", "user", false, "再来一条", 1797134408000L),
                            settings)
                    .orElseThrow();
            assertEquals(LarkAutoReplyLogRecord.STATUS_SKIPPED, r4.status());
            assertTrue(r4.detail().contains("每日回复上限"));
        }
    }

    @Test
    void shouldParseAuthLoginPromptStatusAndSeedFeishuAppCredentials(@TempDir Path tempDir) throws Exception {
        LarkAuthManager.LoginSession session = new LarkAuthManager.LoginSession(
                "lrkl_test", "u-alice", null, Instant.now(), Instant.now().plusSeconds(300));
        LarkAuthManager.parsePromptLine(
                "Please open https://open.feishu.cn/open-apis/authen/v1/authorize?code=1 and enter code WXYZ-5678",
                session);
        LarkAuthManager.LoginSnapshot snap = session.snapshot();
        assertEquals("awaiting_user", snap.status());
        assertEquals("https://open.feishu.cn/open-apis/authen/v1/authorize?code=1", snap.verificationUrl());
        assertEquals("WXYZ-5678", snap.userCode());

        LarkAuthManager.AuthStatusSnapshot authed =
                LarkAuthManager.parseAuthStatusOutput(new LarkCliExecutor.CommandOutcome(
                        0,
                        "{\"authenticated\":true,\"token_valid\":true,\"user_name\":\"Alice\",\"tenant_name\":\"Acme\",\"open_id\":\"ou_123\"}",
                        "",
                        false));
        assertTrue(authed.authenticated());
        assertTrue(authed.tokenValid());
        assertEquals("Alice", authed.accountName());
        assertEquals("Acme", authed.orgName());
        assertEquals("ou_123", authed.userOpenId());

        LarkAuthManager.AuthStatusSnapshot unauthed = LarkAuthManager.parseAuthStatusOutput(
                new LarkCliExecutor.CommandOutcome(1, "", "not logged in", false));
        assertFalse(unauthed.authenticated());

        // Verify lark-cli 1.0.x nested identities.user JSON format
        String larkV1StatusJson =
                """
                {
                  "appId": "cli_demo_app_v1",
                  "brand": "feishu",
                  "identities": {
                    "bot": { "status": "ready", "available": true },
                    "user": {
                      "status": "ready",
                      "available": true,
                      "message": "User identity: ready",
                      "openId": "ou_demo_user_001",
                      "userName": "DemoUser",
                      "tokenStatus": "valid",
                      "grantedAt": "2026-12-13T07:29:18Z"
                    }
                  },
                  "identity": "user"
                }
                """;
        LarkCliExecutor.CommandOutcome larkV1Outcome =
                new LarkCliExecutor.CommandOutcome(0, larkV1StatusJson, "", false);
        LarkAuthManager.AuthStatusSnapshot nestedAuthed = LarkAuthManager.parseAuthStatusOutput(larkV1Outcome);
        assertTrue(nestedAuthed.authenticated());
        assertTrue(nestedAuthed.tokenValid());
        assertEquals("DemoUser", nestedAuthed.accountName());
        assertEquals("ou_demo_user_001", nestedAuthed.userOpenId());
        assertEquals(
                Instant.parse("2026-12-13T07:29:18Z"),
                LarkAuthManager.extractTokenGrantedAt(larkV1Outcome).orElseThrow());

        // Verify pretty-printed JSON error hint extraction
        String prettyErr =
                """
                {
                  "ok": false,
                  "error": {
                    "type": "authorization",
                    "message": "some requested scopes were not granted"
                  }
                }
                """;
        assertEquals(
                "some requested scopes were not granted",
                LarkAuthManager.extractErrorHintFromOutput(prettyErr).orElse(""));

        // Verify automatic reuse of Feishu channel app_id / app_secret into isolated profile config.json
        InMemoryChannelRuntimeConfigRepository channelRepo = new InMemoryChannelRuntimeConfigRepository();
        channelRepo.save("feishu", true, "{\"app_id\":\"cli_demo_app\",\"app_secret\":\"sec_demo_123\"}");
        LarkCliExecutor.ProcessLarkCliExecutor executor = new LarkCliExecutor.ProcessLarkCliExecutor(
                "non-existent-lark-cli", tempDir, channelRepo, ChannelsProperties.defaults());
        assertTrue(executor.isFeishuAppConfigured());
        Path userDir = executor.resolveUserProfileDir("u-alice");
        Path configJson = userDir.resolve(".lark-cli").resolve("config.json");
        assertTrue(Files.isRegularFile(configJson));
        String content = Files.readString(configJson);
        assertTrue(content.contains("\"appId\""));
        assertTrue(content.contains("cli_demo_app"));
        assertTrue(content.contains("sec_demo_123"));
        assertTrue(executor.isProfileAppConfigured("u-alice"));
        assertEquals("cli_demo_app", executor.getProfileConfiguredAppId("u-alice"));

        // Verify updating Feishu channel credentials syncs into existing config.json while preserving other keys
        Files.writeString(configJson, "{\"appId\":\"cli_old\",\"appSecret\":\"sec_old\",\"token_hint\":\"keep_me\"}");
        channelRepo.save("feishu", true, "{\"app_id\":\"cli_new_app\",\"app_secret\":\"sec_new_456\"}");
        executor.resolveUserProfileDir("u-alice");
        String updatedContent = Files.readString(configJson);
        assertTrue(updatedContent.contains("cli_new_app"));
        assertTrue(updatedContent.contains("sec_new_456"));
        assertTrue(updatedContent.contains("keep_me"));
        assertEquals("cli_new_app", executor.getProfileConfiguredAppId("u-alice"));

        // Verify startLogin fails fast with INVALID_ARGUMENT when neither channel nor profile app is configured
        StubLarkCliExecutor unconfiguredCli = new StubLarkCliExecutor();
        unconfiguredCli.binaryInstalled = true;
        unconfiguredCli.feishuAppConfigured = false;
        try (LarkAuthManager authManager = new LarkAuthManager(unconfiguredCli)) {
            WakerException ex = assertThrows(WakerException.class, () -> authManager.startLogin("u-alice"));
            assertEquals(ErrorCode.INVALID_ARGUMENT, ex.errorCode());
            assertTrue(ex.getMessage().contains("IM 渠道"));
        }
    }

    static final class StubLarkCliExecutor implements LarkCliExecutor {
        final List<List<String>> executedArgs = new CopyOnWriteArrayList<>();
        final Map<String, String> chatMessagesByChatId = new ConcurrentHashMap<>();
        boolean binaryInstalled = true;
        boolean feishuAppConfigured = true;
        Path baseDir = Path.of(System.getProperty("java.io.tmpdir"), "waker-lark-test");

        @Override
        public boolean detectBinaryInstalled() {
            return binaryInstalled;
        }

        @Override
        public boolean isFeishuAppConfigured() {
            return feishuAppConfigured;
        }

        @Override
        public Path resolveUserProfileDir(String userId) {
            return baseDir.resolve(userId);
        }

        @Override
        public Path peekUserProfileDir(String userId) {
            return baseDir.resolve(userId);
        }

        @Override
        public boolean hasProfileFiles(String userId) {
            return false;
        }

        @Override
        public boolean clearUserProfileDir(String userId) {
            return true;
        }

        @Override
        public CommandOutcome runCommand(String userId, List<String> args, Duration timeout) {
            executedArgs.add(List.copyOf(args));
            if (args.contains("+chat-messages-list")) {
                int idx = args.indexOf("--chat-id");
                String chatId = (idx >= 0 && idx + 1 < args.size()) ? args.get(idx + 1) : "";
                String payload = chatMessagesByChatId.getOrDefault(chatId, "{\"items\":[]}");
                return new CommandOutcome(0, payload, "", false);
            }
            return new CommandOutcome(0, "{\"ok\":true}", "", false);
        }

        @Override
        public Process startLoginProcess(String userId, List<String> args) {
            throw new UnsupportedOperationException("Not used in unit test");
        }
    }
}
