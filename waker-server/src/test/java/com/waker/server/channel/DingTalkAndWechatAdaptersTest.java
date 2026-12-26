package com.waker.server.channel;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.dingtalk.open.app.api.models.bot.ChatbotMessage;
import com.dingtalk.open.app.api.models.bot.MessageContent;
import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;
import com.waker.common.error.WakerException;
import com.waker.server.channel.bus.ChannelMessageBus;
import com.waker.server.channel.bus.InboundMessage;
import com.waker.server.channel.bus.OutboundMessage;
import com.waker.server.channel.dingtalk.DingTalkStreamChannel;
import com.waker.server.channel.dingtalk.DingTalkStreamTransport;
import com.waker.server.channel.wechat.WechatApiClient;
import com.waker.server.channel.wechat.WechatQrLoginManager;
import com.waker.server.channel.wechat.WechatStreamChannel;
import java.io.IOException;
import java.net.InetSocketAddress;
import java.net.http.HttpClient;
import java.nio.charset.StandardCharsets;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Consumer;
import org.junit.jupiter.api.Test;

class DingTalkAndWechatAdaptersTest {

    @Test
    void dingTalkAdapterPreservesGroupMentionsEnforcesAllowlistAndRepliesViaWebhook() {
        List<String> sentReplies = new ArrayList<>();
        AtomicReference<Consumer<ChatbotMessage>> capturedListener = new AtomicReference<>();

        DingTalkStreamTransport stubTransport = new DingTalkStreamTransport() {
            private boolean connected;

            @Override
            public void start(String clientId, String clientSecret, Consumer<ChatbotMessage> onMessage) {
                this.connected = true;
                capturedListener.set(onMessage);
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
                sentReplies.add(sessionWebhook + "|" + title + "|" + markdownText);
            }
        };

        try (ChannelMessageBus bus = new ChannelMessageBus()) {
            List<InboundMessage> received = new ArrayList<>();
            bus.subscribeInbound(received::add);

            DingTalkStreamChannel channel = new DingTalkStreamChannel(bus, stubTransport);
            channel.start(Map.of(
                    "client_id", "dt-id",
                    "client_secret", "dt-secret",
                    "allowed_users", "staff-allowed"));
            assertTrue(channel.isRunning());
            assertFalse(channel.statusSnapshot().toString().contains("dt-secret"));

            // Non-allowlisted user is dropped
            capturedListener
                    .get()
                    .accept(buildDingTalkMessage("m1", "staff-blocked", "chat-1", "1", "hi", "https://hook/1"));
            assertTrue(received.isEmpty());

            // Group message preserves @ops-oncall mention token without stripping
            capturedListener
                    .get()
                    .accept(buildDingTalkMessage(
                            "m2", "staff-allowed", "grp-1", "2", "@ops-oncall 排查内存 `heap`", "https://hook/grp"));
            assertEquals(1, received.size());
            InboundMessage inbound = received.getFirst();
            assertTrue(inbound.groupChat());
            assertEquals("@ops-oncall 排查内存 `heap`", inbound.text());
            assertEquals("staff-allowed", inbound.externalUserId());

            // Outbound reply uses captured session webhook and adapts markdown
            String receiptId = channel.sendWithReceipt(new OutboundMessage(
                    "dingtalk", "grp-1", "staff-allowed", "m2", "Use `mvn test`", "t-1", List.of(), Map.of()));
            assertFalse(receiptId.isBlank());
            assertEquals(1, sentReplies.size());
            assertTrue(sentReplies.getFirst().contains("https://hook/grp|Waker|Use **mvn test**"));

            channel.stop();
            assertFalse(channel.isRunning());
        }
    }

    @Test
    void wechatQrLoginStateMachineAndGroupStreamPollingWorkEndToEnd() {
        List<String> sentWechatTexts = new ArrayList<>();
        List<Map<String, Object>> pollResponses = new ArrayList<>(List.of(
                Map.of("status", "scaned_but_redirect", "redirect_host", "sz.ilinkai.weixin.qq.com"),
                Map.of("status", "need_verifycode"),
                Map.of(
                        "status",
                        "confirmed",
                        "bot_token",
                        "wx-live-token",
                        "baseurl",
                        "https://ilinkai.weixin.qq.com")));

        WechatApiClient stubClient = new WechatApiClient() {
            @Override
            public Map<String, Object> requestLoginQrCode(String baseUrl) {
                return Map.of("qrcode", "qr-key-1", "qrcode_img_content", "https://weixin.qq.com/qr/1");
            }

            @Override
            public Map<String, Object> requestLoginStatus(
                    String baseUrl, String qrcode, String verifyCode, Duration timeout) {
                return pollResponses.removeFirst();
            }

            @Override
            public Map<String, Object> getUpdates(String baseUrl, String botToken, String cursor, Duration timeout) {
                return Map.of(
                        "get_updates_buf",
                        "cursor-2",
                        "msgs",
                        List.of(Map.of(
                                "msg_id",
                                "wx-m1",
                                "from_user_id",
                                "wx-user-1",
                                "group_id",
                                "wx-room-1",
                                "context_token",
                                "ctx-tok-1",
                                "reply_to_message_id",
                                "wx-out-digest-1",
                                "item_list",
                                List.of(Map.of("type", 1, "text_item", Map.of("text", "@ops-oncall 检查日志"))))));
            }

            @Override
            public void sendTextMessage(
                    String baseUrl, String botToken, String toUserId, String contextToken, String text) {
                sentWechatTexts.add(toUserId + "|" + contextToken + "|" + text);
            }
        };

        WechatQrLoginManager qrManager = new WechatQrLoginManager(stubClient);
        WechatQrLoginManager.QrLoginSnapshot started = qrManager.start("admin-1", Map.of());
        assertEquals("pending", started.status());

        // Another admin cannot hijack active session
        assertThrows(WakerException.class, () -> qrManager.start("admin-2", Map.of()));

        WechatQrLoginManager.QrLoginSnapshot s1 =
                qrManager.poll("admin-1", started.id(), null, creds -> Map.of("provider", "wechat"));
        assertEquals("scanned", s1.status());

        WechatQrLoginManager.QrLoginSnapshot s2 =
                qrManager.poll("admin-1", started.id(), null, creds -> Map.of("provider", "wechat"));
        assertEquals("verification_required", s2.status());

        AtomicReference<Map<String, String>> appliedCreds = new AtomicReference<>();
        WechatQrLoginManager.QrLoginSnapshot s3 = qrManager.poll("admin-1", started.id(), "123456", creds -> {
            appliedCreds.set(creds);
            return Map.of("provider", "wechat", "configured", true);
        });
        assertEquals("confirmed", s3.status());
        assertEquals("wx-live-token", appliedCreds.get().get("bot_token"));

        try (ChannelMessageBus bus = new ChannelMessageBus()) {
            List<InboundMessage> received = new ArrayList<>();
            bus.subscribeInbound(received::add);

            WechatStreamChannel wxChannel = new WechatStreamChannel(bus, stubClient);
            wxChannel.start(Map.of("bot_token", "wx-live-token", "auto_poll", false));
            assertTrue(wxChannel.isRunning());
            assertFalse(wxChannel.statusSnapshot().toString().contains("wx-live-token"));

            wxChannel.pollOnce();
            assertEquals(1, received.size());
            InboundMessage inbound = received.getFirst();
            assertTrue(inbound.groupChat());
            assertEquals("wx-room-1", inbound.externalChatId());
            assertEquals("wx-user-1", inbound.externalUserId());
            assertEquals("wx-out-digest-1", inbound.replyToMessageId());
            assertEquals("@ops-oncall 检查日志", inbound.text());

            wxChannel.send(new OutboundMessage(
                    "wechat", "wx-room-1", "wx-user-1", "wx-m1", "收到！", "t-wx-1", List.of(), Map.of()));
            assertEquals(List.of("wx-room-1|ctx-tok-1|收到！"), sentWechatTexts);

            wxChannel.stop();
            assertFalse(wxChannel.isRunning());
        }
    }

    @Test
    void dingTalkSdkTransportCachesTokenSendsOpenApiAndRejectsInvalidStaffAndFakeWebhookReceipts() throws Exception {
        AtomicInteger tokenCalls = new AtomicInteger();
        AtomicReference<String> lastOtoBody = new AtomicReference<>("");
        AtomicReference<String> lastGroupBody = new AtomicReference<>("");
        AtomicReference<String> nextOtoResponse = new AtomicReference<>("{\"processQueryKey\":\"pqk-user-1\"}");
        AtomicReference<String> nextWebhookResponse = new AtomicReference<>("{\"errcode\":0,\"errmsg\":\"ok\"}");

        HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        int port = server.getAddress().getPort();
        String baseUrl = "http://127.0.0.1:" + port;

        server.createContext("/v1.0/oauth2/accessToken", exchange -> {
            tokenCalls.incrementAndGet();
            writeJson(exchange, 200, "{\"accessToken\":\"tok-live-123\",\"expireIn\":7200}");
        });
        server.createContext("/v1.0/robot/oToMessages/batchSend", exchange -> {
            assertEquals("tok-live-123", exchange.getRequestHeaders().getFirst("x-acs-dingtalk-access-token"));
            lastOtoBody.set(readBody(exchange));
            writeJson(exchange, 200, nextOtoResponse.get());
        });
        server.createContext("/v1.0/robot/groupMessages/send", exchange -> {
            assertEquals("tok-live-123", exchange.getRequestHeaders().getFirst("x-acs-dingtalk-access-token"));
            lastGroupBody.set(readBody(exchange));
            writeJson(exchange, 200, "{\"processQueryKey\":\"pqk-grp-1\"}");
        });
        server.createContext("/webhook", exchange -> writeJson(exchange, 200, nextWebhookResponse.get()));
        server.start();

        try {
            Clock fixedClock = Clock.fixed(Instant.parse("2026-12-26T12:00:00Z"), ZoneOffset.UTC);
            DingTalkStreamTransport.SdkTransport transport =
                    new DingTalkStreamTransport.SdkTransport(HttpClient.newHttpClient(), baseUrl, fixedClock);
            assertTrue(transport.supportsOpenApi());

            // 1. User OpenAPI push returns real processQueryKey and caches accessToken
            String userReceipt = transport.sendOpenApiUserMarkdownWithReceipt(
                    "dt-app-1", "dt-secret-1", "manager4993", "Alert", "Hello");
            assertEquals("pqk-user-1", userReceipt);
            assertTrue(lastOtoBody.get().contains("\"userIds\":[\"manager4993\"]"));
            assertTrue(lastOtoBody.get().contains("\"msgKey\":\"sampleMarkdown\""));

            // 2. Group OpenAPI push reuses cached accessToken
            String grpReceipt = transport.sendOpenApiGroupMarkdownWithReceipt(
                    "dt-app-1", "dt-secret-1", "cidGroup01==", "Alert", "Group Hello");
            assertEquals("pqk-grp-1", grpReceipt);
            assertTrue(lastGroupBody.get().contains("\"openConversationId\":\"cidGroup01==\""));
            assertEquals(1, tokenCalls.get());

            // 3. invalidStaffIdList must throw
            nextOtoResponse.set("{\"invalidStaffIdList\":[\"bad_user\"],\"processQueryKey\":\"pqk-ignored\"}");
            IllegalStateException invalidEx = assertThrows(
                    IllegalStateException.class,
                    () -> transport.sendOpenApiUserMarkdownWithReceipt(
                            "dt-app-1", "dt-secret-1", "bad_user", "Alert", "Hello"));
            assertTrue(invalidEx.getMessage().contains("invalidStaffId"));

            // 4. flowControlledStaffIdList must throw
            nextOtoResponse.set("{\"flowControlledStaffIdList\":[\"hot_user\"],\"processQueryKey\":\"pqk-ignored\"}");
            IllegalStateException flowEx = assertThrows(
                    IllegalStateException.class,
                    () -> transport.sendOpenApiUserMarkdownWithReceipt(
                            "dt-app-1", "dt-secret-1", "hot_user", "Alert", "Hello"));
            assertTrue(flowEx.getMessage().contains("flow controlled"));

            // 5. Empty processQueryKey must throw
            nextOtoResponse.set("{}");
            assertThrows(
                    IllegalStateException.class,
                    () -> transport.sendOpenApiUserMarkdownWithReceipt(
                            "dt-app-1", "dt-secret-1", "manager4993", "Alert", "Hello"));

            // 6. Webhook without receipt ID returns empty string instead of fake UUID
            assertEquals("", transport.sendWebhookMarkdownWithReceipt(baseUrl + "/webhook", "Alert", "Body"));

            // 7. Webhook errcode != 0 must throw
            nextWebhookResponse.set("{\"errcode\":310000,\"errmsg\":\"keywords not in content\"}");
            IllegalStateException whEx = assertThrows(
                    IllegalStateException.class,
                    () -> transport.sendWebhookMarkdownWithReceipt(baseUrl + "/webhook", "Alert", "Body"));
            assertTrue(whEx.getMessage().contains("310000"));
        } finally {
            server.stop(0);
        }
    }

    @Test
    void dingTalkChannelExplicitOpenApiNeverFallsBackToStaleWebhookAndRejectsEmptyReceipt() {
        AtomicInteger webhookCalls = new AtomicInteger();
        AtomicReference<String> nextUserReceipt = new AtomicReference<>("");
        AtomicReference<RuntimeException> nextUserError = new AtomicReference<>();

        DingTalkStreamTransport openApiStub = new DingTalkStreamTransport() {
            private boolean connected;

            @Override
            public void start(String clientId, String clientSecret, Consumer<ChatbotMessage> onMessage) {
                this.connected = true;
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
            public boolean supportsOpenApi() {
                return true;
            }

            @Override
            public String sendOpenApiUserMarkdownWithReceipt(
                    String clientId, String clientSecret, String userId, String title, String markdownText) {
                if (nextUserError.get() != null) {
                    throw nextUserError.get();
                }
                return nextUserReceipt.get();
            }

            @Override
            public void sendWebhookMarkdown(String sessionWebhook, String title, String markdownText) {
                webhookCalls.incrementAndGet();
            }

            @Override
            public String sendWebhookMarkdownWithReceipt(String sessionWebhook, String title, String markdownText) {
                webhookCalls.incrementAndGet();
                return "wh-receipt";
            }
        };

        try (ChannelMessageBus bus = new ChannelMessageBus()) {
            DingTalkStreamChannel channel = new DingTalkStreamChannel(bus, openApiStub);
            channel.start(Map.of("client_id", "dt-id", "client_secret", "dt-secret"));
            channel.onChatbotMessage(
                    buildDingTalkMessage("m1", "staff-1", "grp-1", "2", "hello", "https://stale-hook/1"));

            // OpenAPI failure must propagate without falling back to stale sessionWebhook
            nextUserError.set(new IllegalStateException("DingTalk invalidStaffId: bad_staff"));
            assertThrows(
                    IllegalStateException.class,
                    () -> channel.sendWithReceipt(new OutboundMessage(
                            "dingtalk",
                            "grp-1",
                            "bad_staff",
                            null,
                            "alert",
                            "t-1",
                            List.of(),
                            Map.of(
                                    "prefer_openapi", true,
                                    "explicit_target", true,
                                    "target_type", "user"))));
            assertEquals(0, webhookCalls.get());

            // OpenAPI empty receipt must throw
            nextUserError.set(null);
            nextUserReceipt.set("");
            assertThrows(
                    IllegalStateException.class,
                    () -> channel.sendWithReceipt(new OutboundMessage(
                            "dingtalk",
                            "",
                            "manager4993",
                            null,
                            "alert",
                            "t-1",
                            List.of(),
                            Map.of("explicit_target", true, "target_type", "user"))));
            assertEquals(0, webhookCalls.get());

            // Valid receipt succeeds
            nextUserReceipt.set("pqk-ok-9");
            assertEquals(
                    "pqk-ok-9",
                    channel.sendWithReceipt(new OutboundMessage(
                            "dingtalk",
                            "",
                            "manager4993",
                            null,
                            "alert",
                            "t-1",
                            List.of(),
                            Map.of("explicit_target", true, "target_type", "user"))));

            // Missing webhook when OpenAPI is disabled/not preferred throws instead of returning ""
            channel.stop();
            assertThrows(
                    IllegalStateException.class,
                    () -> channel.sendWithReceipt(new OutboundMessage(
                            "dingtalk", "unknown-chat", "u1", null, "hi", "t-1", List.of(), Map.of())));
        }
    }

    private static String readBody(HttpExchange exchange) throws IOException {
        return new String(exchange.getRequestBody().readAllBytes(), StandardCharsets.UTF_8);
    }

    private static void writeJson(HttpExchange exchange, int status, String body) throws IOException {
        byte[] bytes = body.getBytes(StandardCharsets.UTF_8);
        exchange.getResponseHeaders().add("Content-Type", "application/json; charset=UTF-8");
        exchange.sendResponseHeaders(status, bytes.length);
        exchange.getResponseBody().write(bytes);
        exchange.close();
    }

    private static ChatbotMessage buildDingTalkMessage(
            String msgId, String staffId, String conversationId, String conversationType, String text, String webhook) {
        ChatbotMessage msg = new ChatbotMessage();
        msg.setMsgId(msgId);
        msg.setSenderStaffId(staffId);
        msg.setSenderNick("Tester");
        msg.setConversationId(conversationId);
        msg.setConversationType(conversationType);
        msg.setSessionWebhook(webhook);
        MessageContent content = new MessageContent();
        content.setContent(text);
        msg.setText(content);
        return msg;
    }
}
