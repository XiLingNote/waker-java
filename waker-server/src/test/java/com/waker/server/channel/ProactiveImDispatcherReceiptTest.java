package com.waker.server.channel;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.dingtalk.open.app.api.models.bot.ChatbotMessage;
import com.lark.oapi.service.im.v1.model.P2MessageReceiveV1;
import com.waker.server.channel.bus.ChannelMessageBus;
import com.waker.server.channel.bus.OutboundMessage;
import com.waker.server.channel.core.ChannelService;
import com.waker.server.channel.dingtalk.DingTalkStreamChannel;
import com.waker.server.channel.dingtalk.DingTalkStreamTransport;
import com.waker.server.channel.feishu.FeishuStreamChannel;
import com.waker.server.channel.feishu.FeishuStreamTransport;
import com.waker.server.channel.policy.DwsDirectSender;
import com.waker.server.channel.policy.ProactiveImDispatcher;
import com.waker.server.channel.policy.ProactiveSessionTracker;
import com.waker.server.dws.DwsCliExecutor;
import com.waker.server.dws.DwsPersonalAssistantService;
import com.waker.storage.channel.InMemoryChannelConnectionRepository;
import com.waker.storage.channel.InMemoryChannelThreadBindingRepository;
import com.waker.storage.dws.InMemoryDwsAutoReplyLogRepository;
import com.waker.storage.dws.InMemoryDwsAutoReplySettingsRepository;
import com.waker.storage.scheduler.InMemoryNotificationOutboxRepository;
import com.waker.storage.scheduler.NotificationOutboxRecord;
import com.waker.storage.signal.InMemoryProactiveDigestRepository;
import com.waker.storage.signal.ProactiveDigestRecord;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneId;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Consumer;
import org.junit.jupiter.api.Test;

class ProactiveImDispatcherReceiptTest {

    @Test
    void dwsSendDirectDmWithReceiptVerifiesReceiptAndNeverFallsBackOnExplicitRecipient() {
        List<List<String>> recordedCommands = new ArrayList<>();
        AtomicReference<DwsCliExecutor.CommandOutcome> nextOutcome = new AtomicReference<>();

        DwsCliExecutor stubExecutor = new DwsCliExecutor() {
            @Override
            public boolean isAvailable() {
                return true;
            }

            @Override
            public CommandOutcome exec(String userId, List<String> args, Duration timeout) {
                recordedCommands.add(List.copyOf(args));
                if (args.contains("+me")) {
                    throw new AssertionError("Must not call contact +me when explicit recipient is provided");
                }
                return nextOutcome.get();
            }

            @Override
            public Process startLongRunning(String userId, List<String> args) {
                throw new UnsupportedOperationException();
            }
        };

        DwsPersonalAssistantService service = new DwsPersonalAssistantService(
                new InMemoryDwsAutoReplySettingsRepository(),
                new InMemoryDwsAutoReplyLogRepository(),
                stubExecutor,
                null,
                (u, s, e, ev) -> "",
                Clock.fixed(Instant.parse("2026-12-26T12:00:00Z"), ZoneOffset.UTC));

        // Explicit recipient with real messageId succeeds
        nextOutcome.set(new DwsCliExecutor.CommandOutcome(
                0, "{\"ok\":true,\"data\":{\"openMsgId\":\"dws-msg-777\"}}", "", false));
        String receipt = service.sendDirectDmWithReceipt("u1", "张三", "hello");
        assertEquals("dws-msg-777", receipt);
        assertTrue(recordedCommands.getFirst().contains("张三"));

        // Explicit recipient success JSON without explicit ID produces deterministic dws-ok:<hash>
        nextOutcome.set(new DwsCliExecutor.CommandOutcome(0, "{\"ok\":true}", "", false));
        String hashReceipt = service.sendDirectDmWithReceipt("u1", "张三", "hello2");
        assertTrue(hashReceipt.startsWith("dws-ok:"));
        assertEquals("dws-ok:".length() + 16, hashReceipt.length());

        // Error field in JSON with exit code 0 must throw
        nextOutcome.set(
                new DwsCliExecutor.CommandOutcome(0, "{\"ok\":false,\"error\":\"recipient not found\"}", "", false));
        IllegalStateException errEx =
                assertThrows(IllegalStateException.class, () -> service.sendDirectDmWithReceipt("u1", "不存在的人", "hi"));
        assertTrue(errEx.getMessage().contains("recipient not found"));

        // Empty stdout must throw
        nextOutcome.set(new DwsCliExecutor.CommandOutcome(0, "   ", "", false));
        assertThrows(IllegalStateException.class, () -> service.sendDirectDmWithReceipt("u1", "张三", "hi"));

        // Non-zero exit code must throw
        nextOutcome.set(new DwsCliExecutor.CommandOutcome(1, "", "user lookup failed", false));
        IllegalStateException failEx =
                assertThrows(IllegalStateException.class, () -> service.sendDirectDmWithReceipt("u1", "不存在的人", "hi"));
        assertTrue(failEx.getMessage().contains("user lookup failed"));
    }

    @Test
    void explicitTargetNeverFallsBackToExistingBindingAndSupportsGroupAndUserOpenApiRouting() {
        MutableClock clock = new MutableClock(Instant.parse("2026-12-26T12:00:00Z"));
        InMemoryNotificationOutboxRepository outboxRepo = new InMemoryNotificationOutboxRepository();
        InMemoryProactiveDigestRepository digestRepo = new InMemoryProactiveDigestRepository();
        InMemoryChannelConnectionRepository connRepo = new InMemoryChannelConnectionRepository();
        InMemoryChannelThreadBindingRepository bindingRepo = new InMemoryChannelThreadBindingRepository();

        // Seed existing connection + group binding
        connRepo.upsertConnected(
                "u1",
                "dingtalk",
                "manager4993",
                "Alice",
                "corp-1",
                "Corp",
                "[]",
                "{\"session_webhook\":\"https://stale\"}");
        bindingRepo.upsert(
                "u1",
                "dingtalk",
                "cidExistingGroup==",
                "manager4993",
                "thr-existing",
                "sess-existing",
                "ops-oncall",
                "{\"workspace_name\":\"SRE\",\"session_webhook\":\"https://stale\"}");

        List<String> userTargets = new ArrayList<>();
        List<String> groupTargets = new ArrayList<>();
        AtomicInteger webhookCalls = new AtomicInteger();

        DingTalkStreamTransport openApiStub = new DingTalkStreamTransport() {
            private boolean connected;

            @Override
            public void start(String clientId, String clientSecret, Consumer<ChatbotMessage> onMessage) {
                connected = true;
            }

            @Override
            public void stop() {
                connected = false;
            }

            @Override
            public boolean isConnected() {
                return connected;
            }

            @Override
            public boolean supportsOpenApi() {
                return true;
            }

            @Override
            public String sendOpenApiUserMarkdownWithReceipt(
                    String clientId, String clientSecret, String userId, String title, String markdownText) {
                userTargets.add(userId);
                if ("wrong_staff".equals(userId)) {
                    throw new IllegalStateException("DingTalk invalidStaffId: wrong_staff");
                }
                return "pqk-user-" + userId;
            }

            @Override
            public String sendOpenApiGroupMarkdownWithReceipt(
                    String clientId,
                    String clientSecret,
                    String openConversationId,
                    String title,
                    String markdownText) {
                groupTargets.add(openConversationId);
                return "pqk-grp-" + openConversationId;
            }

            @Override
            public void sendWebhookMarkdown(String sessionWebhook, String title, String markdownText) {
                webhookCalls.incrementAndGet();
            }
        };

        try (ChannelMessageBus bus = new ChannelMessageBus();
                ChannelService channelService = new ChannelService(bus)) {
            DingTalkStreamChannel dtChannel = new DingTalkStreamChannel(bus, openApiStub);
            channelService.registerAdapter(dtChannel);
            assertTrue(channelService.configureChannel(
                    "dingtalk", Map.of("client_id", "dt-id", "client_secret", "dt-sec")));

            ProactiveImDispatcher dispatcher = new ProactiveImDispatcher(
                    outboxRepo,
                    digestRepo,
                    connRepo,
                    bindingRepo,
                    null,
                    channelService,
                    new ProactiveSessionTracker(),
                    clock);

            ProactiveDigestRecord digest = new ProactiveDigestRecord(
                    "dig-1",
                    "u1",
                    "proj-1",
                    "ops-oncall",
                    "ev-1",
                    "proactive:proj-1:ev-1",
                    "CPU High",
                    "CPU > 95%",
                    "high",
                    "dingtalk",
                    "pending",
                    null,
                    clock.instant(),
                    clock.instant());
            digestRepo.create(digest);

            // 1. Wrong explicit userId fails directly without falling back to manager4993 or cidExistingGroup==
            NotificationOutboxRecord badOutbox =
                    dispatcher.enqueueAndDispatchDigest(digest, "dingtalk", "wrong_staff", true);
            assertEquals("failed", badOutbox.status());
            assertTrue(badOutbox.lastError().contains("wrong_staff"));
            assertNull(badOutbox.deliveryReceipt());
            assertEquals(List.of("wrong_staff"), userTargets);
            assertTrue(groupTargets.isEmpty());
            assertEquals(0, webhookCalls.get());
            assertFalse(bindingRepo
                    .findByChannelAndExternal("dingtalk", "wrong_staff", "wrong_staff")
                    .isPresent());

            // 2. Explicit group ID cidTargetGroup== routes to OpenAPI groupMessages/send
            NotificationOutboxRecord grpOutbox =
                    dispatcher.enqueueAndDispatchDigest(digest, "dingtalk", "cidTargetGroup==", true);
            assertEquals("sent", grpOutbox.status());
            assertEquals("pqk-grp-cidTargetGroup==", grpOutbox.deliveryReceipt());
            assertNotNull(grpOutbox.deliveredAt());
            assertEquals(List.of("cidTargetGroup=="), groupTargets);
            assertEquals(0, webhookCalls.get());
            assertEquals("delivered", digestRepo.findById("dig-1").orElseThrow().deliveryStatus());
        }
    }

    @Test
    void enforcesExponentialBackoffDeadLetterEmptyReceiptRejectionAndImmediateDispatchById() {
        MutableClock clock = new MutableClock(Instant.parse("2026-12-26T12:00:00Z"));
        InMemoryNotificationOutboxRepository outboxRepo = new InMemoryNotificationOutboxRepository();
        InMemoryProactiveDigestRepository digestRepo = new InMemoryProactiveDigestRepository();
        InMemoryChannelConnectionRepository connRepo = new InMemoryChannelConnectionRepository();
        InMemoryChannelThreadBindingRepository bindingRepo = new InMemoryChannelThreadBindingRepository();

        AtomicInteger dwsCalls = new AtomicInteger();
        AtomicReference<String> nextDwsReceipt = new AtomicReference<>("");
        DwsDirectSender stubDws = (userId, recipient, content) -> {
            dwsCalls.incrementAndGet();
            return nextDwsReceipt.get();
        };

        try (ChannelMessageBus bus = new ChannelMessageBus();
                ChannelService channelService = new ChannelService(bus)) {
            ProactiveImDispatcher dispatcher = new ProactiveImDispatcher(
                    outboxRepo,
                    digestRepo,
                    connRepo,
                    bindingRepo,
                    null,
                    channelService,
                    new ProactiveSessionTracker(),
                    clock,
                    stubDws);

            Instant t0 = clock.instant();
            outboxRepo.enqueue(new NotificationOutboxRecord(
                    "obx-backoff",
                    "u1",
                    null,
                    "dws",
                    "{\"digest_id\":\"d1\",\"title\":\"Test\",\"recipient\":\"Alice\"}",
                    "pending",
                    0,
                    null,
                    t0,
                    t0,
                    5,
                    null,
                    null));

            // Attempt 1: empty receipt rejected -> failed, retryCount=1
            ProactiveImDispatcher.DispatchResult r1 = dispatcher.dispatchPendingOutbox(10);
            assertEquals(1, r1.processedCount());
            assertEquals(1, r1.failedCount());
            NotificationOutboxRecord after1 = outboxRepo.findById("obx-backoff").orElseThrow();
            assertEquals("failed", after1.status());
            assertEquals(1, after1.retryCount());
            assertTrue(after1.lastError().contains("Empty delivery receipt"));

            // Backoff for retryCount=1 is 30s; verify computeRetryBackoff formula
            assertEquals(Duration.ofSeconds(30), ProactiveImDispatcher.computeRetryBackoff(1));
            assertEquals(Duration.ofSeconds(60), ProactiveImDispatcher.computeRetryBackoff(2));
            assertEquals(Duration.ofSeconds(120), ProactiveImDispatcher.computeRetryBackoff(3));
            assertEquals(Duration.ofSeconds(600), ProactiveImDispatcher.computeRetryBackoff(10));

            // Simulate retryCount=2 with updatedAt = now - 40s (passes repo 30s filter but fails 60s exponential
            // backoff!)
            Instant retry2Updated = clock.instant().minusSeconds(40);
            outboxRepo.enqueue(new NotificationOutboxRecord(
                    "obx-exp-skip",
                    "u1",
                    null,
                    "dws",
                    "{\"digest_id\":\"d2\",\"title\":\"Test2\",\"recipient\":\"Bob\"}",
                    "failed",
                    2,
                    "prev err",
                    t0,
                    retry2Updated,
                    5,
                    null,
                    null));
            int callsBefore = dwsCalls.get();
            ProactiveImDispatcher.DispatchResult rSkip = dispatcher.dispatchPendingOutbox(10);
            assertEquals(0, rSkip.processedCount());
            assertEquals(callsBefore, dwsCalls.get());
            assertTrue(rSkip.skippedCount() >= 1);

            // dispatchOutboxById bypasses backoff immediately
            nextDwsReceipt.set("dws-live-ok-1");
            NotificationOutboxRecord forced = dispatcher.dispatchOutboxById("obx-exp-skip");
            assertEquals("sent", forced.status());
            assertEquals("dws-live-ok-1", forced.deliveryReceipt());

            // Exhaust retries until dead_letter
            nextDwsReceipt.set("");
            for (int i = 0; i < 4; i++) {
                dispatcher.dispatchOutboxById("obx-backoff");
            }
            NotificationOutboxRecord dead = outboxRepo.findById("obx-backoff").orElseThrow();
            assertEquals("dead_letter", dead.status());
            assertEquals(5, dead.retryCount());
        }
    }

    @Test
    void feishuChannelThrowsWhenCardAndFallbackBothFailOrReceiptIsBlank() {
        AtomicReference<String> fallbackReturn = new AtomicReference<>("");
        FeishuStreamTransport failingTransport = new FeishuStreamTransport() {
            private boolean connected;

            @Override
            public void start(String appId, String appSecret, Consumer<P2MessageReceiveV1> onMessage) {
                connected = true;
            }

            @Override
            public void stop() {
                connected = false;
            }

            @Override
            public boolean isConnected() {
                return connected;
            }

            @Override
            public String replyMessage(String messageId, String msgType, String contentJson) {
                throw new IllegalStateException("feishu down");
            }

            @Override
            public String createMessage(String receiveIdType, String receiveId, String msgType, String contentJson) {
                if ("interactive".equals(msgType)) {
                    throw new IllegalStateException("card rejected");
                }
                if (fallbackReturn.get() == null) {
                    throw new IllegalStateException("plain text rejected");
                }
                return fallbackReturn.get();
            }
        };

        try (ChannelMessageBus bus = new ChannelMessageBus()) {
            FeishuStreamChannel channel = new FeishuStreamChannel(bus, failingTransport);
            channel.start(Map.of("app_id", "cli_1", "app_secret", "sec_1"));

            // Blank receipt must throw
            fallbackReturn.set("");
            assertThrows(
                    IllegalStateException.class,
                    () -> channel.sendWithReceipt(
                            new OutboundMessage("feishu", "oc_1", "", null, "hi", "t-1", List.of(), Map.of())));

            // Both card & fallback failures must throw
            fallbackReturn.set(null);
            assertThrows(
                    IllegalStateException.class,
                    () -> channel.sendWithReceipt(
                            new OutboundMessage("feishu", "oc_1", "", null, "hi", "t-1", List.of(), Map.of())));

            // Empty target must throw
            assertThrows(
                    IllegalStateException.class,
                    () -> channel.sendWithReceipt(
                            new OutboundMessage("feishu", "", "", null, "hi", "t-1", List.of(), Map.of())));
        }
    }

    private static final class MutableClock extends Clock {
        private Instant current;

        MutableClock(Instant initial) {
            this.current = initial;
        }

        @Override
        public ZoneId getZone() {
            return ZoneOffset.UTC;
        }

        @Override
        public Clock withZone(ZoneId zone) {
            return this;
        }

        @Override
        public Instant instant() {
            return current;
        }
    }
}
