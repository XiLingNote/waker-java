package com.waker.server.channel;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.dingtalk.open.app.api.models.bot.ChatbotMessage;
import com.dingtalk.open.app.api.models.bot.MessageContent;
import com.waker.common.error.WakerException;
import com.waker.server.channel.bus.ChannelMessageBus;
import com.waker.server.channel.bus.InboundMessage;
import com.waker.server.channel.bus.OutboundMessage;
import com.waker.server.channel.dingtalk.DingTalkStreamChannel;
import com.waker.server.channel.dingtalk.DingTalkStreamTransport;
import com.waker.server.channel.wechat.WechatApiClient;
import com.waker.server.channel.wechat.WechatQrLoginManager;
import com.waker.server.channel.wechat.WechatStreamChannel;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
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
