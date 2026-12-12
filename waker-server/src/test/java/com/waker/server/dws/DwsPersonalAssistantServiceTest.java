package com.waker.server.dws;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.waker.common.error.ErrorCode;
import com.waker.common.error.WakerException;
import com.waker.runtime.employee.InMemoryDigitalEmployeeRegistry;
import com.waker.storage.dws.DwsAutoReplyLogRecord;
import com.waker.storage.dws.DwsAutoReplySettingsRecord;
import com.waker.storage.dws.InMemoryDwsAutoReplyLogRepository;
import com.waker.storage.dws.InMemoryDwsAutoReplySettingsRepository;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.List;
import java.util.Optional;
import java.util.concurrent.CopyOnWriteArrayList;
import org.junit.jupiter.api.Test;

class DwsPersonalAssistantServiceTest {

    @Test
    void shouldHandleDraftModeConfirmSendAndPreventDuplicateSend() {
        InMemoryDwsAutoReplySettingsRepository settingsRepo = new InMemoryDwsAutoReplySettingsRepository();
        InMemoryDwsAutoReplyLogRepository logRepo = new InMemoryDwsAutoReplyLogRepository();
        RecordingDwsCliExecutor cli = new RecordingDwsCliExecutor();
        Clock fixedClock = Clock.fixed(Instant.parse("2026-12-12T08:00:00Z"), ZoneOffset.UTC);

        try (DwsPersonalAssistantService service = new DwsPersonalAssistantService(
                settingsRepo,
                logRepo,
                cli,
                new InMemoryDigitalEmployeeRegistry(),
                (uid, settings, emp, event) -> "收到，我稍后回复你：" + event.content(),
                fixedClock)) {

            settingsRepo.save(new DwsAutoReplySettingsRecord(
                    "u-alice",
                    true,
                    DwsAutoReplySettingsRecord.MODE_DRAFT,
                    DwsAutoReplySettingsRecord.SCOPE_DIRECT,
                    null,
                    "开会中，简短礼貌回复",
                    List.of(),
                    20,
                    60,
                    0,
                    fixedClock.instant(),
                    fixedClock.instant()));

            String ndjson =
                    """
                    {"type":"user_im_message_receive_o2o_all","event_id":"ev-101","conversation_id":"cid-dm-1","sender":"张三","sender_open_dingtalk_id":"odid-zhang","content":"下午三点评审会准时参加吗？"}
                    """;

            Optional<DwsAutoReplyLogRecord> draftOpt = service.handleIncomingNdjsonLine("u-alice", "direct", ndjson);
            assertTrue(draftOpt.isPresent());
            DwsAutoReplyLogRecord draft = draftOpt.get();
            assertEquals(DwsAutoReplyLogRecord.STATUS_DRAFT, draft.status());
            assertTrue(draft.replyText().contains("下午三点评审会准时参加吗？"));
            assertTrue(cli.executedArgs.isEmpty(), "Draft mode must not send automatically");

            // Duplicate event must be deduplicated
            assertTrue(service.handleIncomingNdjsonLine("u-alice", "direct", ndjson)
                    .isEmpty());

            // Confirm and send edited draft
            DwsAutoReplyLogRecord sent = service.sendDraft("u-alice", draft.id(), "准时参加，已记入日程。");
            assertEquals(DwsAutoReplyLogRecord.STATUS_SENT, sent.status());
            assertEquals("准时参加，已记入日程。", sent.replyText());
            assertEquals(1, cli.executedArgs.size());
            List<String> cmd = cli.executedArgs.get(0);
            assertTrue(cmd.contains("+messages-send"));
            assertTrue(cmd.contains("--open-dingtalk-id"));
            assertTrue(cmd.contains("odid-zhang"));
            assertTrue(cmd.contains("--idempotency-key"));

            // Second send must be rejected by CAS conflict
            WakerException conflict =
                    assertThrows(WakerException.class, () -> service.sendDraft("u-alice", draft.id(), "重复发送"));
            assertEquals(ErrorCode.CONFLICT, conflict.errorCode());
        }
    }

    @Test
    void shouldAutoSendGroupAtMeAndEnforceExcludedSendersCooldownAndNonMessageFilter() {
        InMemoryDwsAutoReplySettingsRepository settingsRepo = new InMemoryDwsAutoReplySettingsRepository();
        InMemoryDwsAutoReplyLogRepository logRepo = new InMemoryDwsAutoReplyLogRepository();
        RecordingDwsCliExecutor cli = new RecordingDwsCliExecutor();
        Clock fixedClock = Clock.fixed(Instant.parse("2026-12-12T08:00:00Z"), ZoneOffset.UTC);

        try (DwsPersonalAssistantService service = new DwsPersonalAssistantService(
                settingsRepo,
                logRepo,
                cli,
                new InMemoryDigitalEmployeeRegistry(),
                (uid, settings, emp, event) -> event.content().contains("广播") ? "[SKIP]" : "好的，我先记下稍后处理。",
                fixedClock)) {

            settingsRepo.save(new DwsAutoReplySettingsRecord(
                    "u-bob",
                    true,
                    DwsAutoReplySettingsRecord.MODE_AUTO,
                    DwsAutoReplySettingsRecord.SCOPE_BOTH,
                    null,
                    "",
                    List.of("HR通知"),
                    20,
                    120,
                    0,
                    fixedClock.instant(),
                    fixedClock.instant()));

            // 1. Group @me message -> auto-send to --group <conversation_id>
            String groupMsg =
                    """
                    {"type":"user_im_message_receive_group_at_me","event_id":"ev-g1","conversation_id":"cid-grp-1","sender":"李四","sender_open_dingtalk_id":"odid-li","content":"@Bob 请确认发布窗口"}
                    """;
            DwsAutoReplyLogRecord sent =
                    service.handleIncomingNdjsonLine("u-bob", "at_me", groupMsg).orElseThrow();
            assertEquals(DwsAutoReplyLogRecord.STATUS_SENT, sent.status());
            assertEquals(1, cli.executedArgs.size());
            assertTrue(cli.executedArgs.get(0).contains("--group"));
            assertTrue(cli.executedArgs.get(0).contains("cid-grp-1"));

            // 2. Second message in same conversation within 120s cooldown -> skipped
            String cooldownMsg =
                    """
                    {"type":"user_im_message_receive_group_at_me","event_id":"ev-g2","conversation_id":"cid-grp-1","sender":"李四","sender_open_dingtalk_id":"odid-li","content":"收到请回复"}
                    """;
            DwsAutoReplyLogRecord cooled = service.handleIncomingNdjsonLine("u-bob", "at_me", cooldownMsg)
                    .orElseThrow();
            assertEquals(DwsAutoReplyLogRecord.STATUS_SKIPPED, cooled.status());
            assertTrue(cooled.detail().contains("冷却"));

            // 3. Excluded sender -> skipped
            String excludedMsg =
                    """
                    {"type":"user_im_message_receive_o2o_all","event_id":"ev-ex1","conversation_id":"cid-hr","sender":"HR通知","sender_open_dingtalk_id":"odid-hr","content":"请填写体检问卷"}
                    """;
            DwsAutoReplyLogRecord excluded = service.handleIncomingNdjsonLine("u-bob", "direct", excludedMsg)
                    .orElseThrow();
            assertEquals(DwsAutoReplyLogRecord.STATUS_SKIPPED, excluded.status());
            assertTrue(excluded.detail().contains("免打扰"));

            // 4. Model returns [SKIP] -> skipped without sending
            String skipMsg =
                    """
                    {"type":"user_im_message_receive_o2o_all","event_id":"ev-sk1","conversation_id":"cid-other","sender":"王五","sender_open_dingtalk_id":"odid-wang","content":"系统广播：机房巡检完成"}
                    """;
            DwsAutoReplyLogRecord modelSkipped =
                    service.handleIncomingNdjsonLine("u-bob", "direct", skipMsg).orElseThrow();
            assertEquals(DwsAutoReplyLogRecord.STATUS_SKIPPED, modelSkipped.status());
            assertEquals(1, cli.executedArgs.size());

            // 5. Read receipt / reaction events -> ignored completely
            String readReceipt =
                    """
                    {"type":"user_im_message_read","event_id":"ev-r1","conversation_id":"cid-grp-1","content":"ignored"}
                    """;
            assertTrue(service.handleIncomingNdjsonLine("u-bob", "at_me", readReceipt)
                    .isEmpty());
        }
    }

    @Test
    void shouldParseDeviceLoginPromptAndAuthStatusSafely() {
        DwsDeviceLoginManager.LoginSession session = new DwsDeviceLoginManager.LoginSession(
                "dwsl_test", "u-alice", null, Instant.now(), Instant.now().plusSeconds(300));
        DwsDeviceLoginManager.parsePromptLine("请访问 https://login.dingtalk.com/oauth2/device 并输入验证码 ABCD-1234", session);
        DwsDeviceLoginManager.LoginSnapshot snap = session.snapshot();
        assertEquals("awaiting_user", snap.status());
        assertEquals("https://login.dingtalk.com/oauth2/device", snap.verificationUrl());
        assertEquals("ABCD-1234", snap.userCode());

        DwsDeviceLoginManager.AuthStatusSnapshot auth =
                DwsDeviceLoginManager.parseAuthStatusOutput(new DwsCliExecutor.CommandOutcome(
                        0,
                        "{\"authenticated\":true,\"token_valid\":true,\"user_name\":\"Alice\",\"corp_name\":\"DemoCorp\",\"profile\":\"c1:u1\"}",
                        "",
                        false));
        assertTrue(auth.authenticated());
        assertTrue(auth.tokenValid());
        assertEquals("Alice", auth.accountName());
        assertEquals("DemoCorp", auth.orgName());

        DwsDeviceLoginManager.AuthStatusSnapshot unauth = DwsDeviceLoginManager.parseAuthStatusOutput(
                new DwsCliExecutor.CommandOutcome(1, "", "not logged in", false));
        assertFalse(unauth.authenticated());
    }

    private static final class RecordingDwsCliExecutor implements DwsCliExecutor {
        final List<List<String>> executedArgs = new CopyOnWriteArrayList<>();

        @Override
        public boolean isAvailable() {
            return false; // Avoid spawning real OS processes during unit tests
        }

        @Override
        public CommandOutcome exec(String userId, List<String> args, Duration timeout) {
            executedArgs.add(List.copyOf(args));
            return new CommandOutcome(0, "{\"ok\":true}", "", false);
        }

        @Override
        public Process startLongRunning(String userId, List<String> args) {
            throw new UnsupportedOperationException("Not used in unit test");
        }
    }
}
