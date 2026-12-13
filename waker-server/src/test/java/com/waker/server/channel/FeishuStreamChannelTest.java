package com.waker.server.channel;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.lark.oapi.service.im.v1.model.EventMessage;
import com.lark.oapi.service.im.v1.model.EventSender;
import com.lark.oapi.service.im.v1.model.MentionEvent;
import com.lark.oapi.service.im.v1.model.P2MessageReceiveV1;
import com.lark.oapi.service.im.v1.model.P2MessageReceiveV1Data;
import com.lark.oapi.service.im.v1.model.UserId;
import com.waker.server.channel.bus.ChannelMessageBus;
import com.waker.server.channel.bus.InboundMessage;
import com.waker.server.channel.bus.InboundMessageType;
import com.waker.server.channel.bus.OutboundMessage;
import com.waker.server.channel.feishu.FeishuStreamChannel;
import com.waker.server.channel.feishu.FeishuStreamTransport;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Consumer;
import org.junit.jupiter.api.Test;

class FeishuStreamChannelTest {

    @Test
    void handlesGroupAndDirectInboundMessagesAllowlistMentionCleanupAndOutboundDelivery() {
        List<String> replies = new ArrayList<>();
        List<String> creates = new ArrayList<>();
        AtomicReference<Consumer<P2MessageReceiveV1>> capturedListener = new AtomicReference<>();

        FeishuStreamTransport stubTransport = new FeishuStreamTransport() {
            private boolean connected;

            @Override
            public void start(String appId, String appSecret, Consumer<P2MessageReceiveV1> onMessage) {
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
            public String replyMessage(String messageId, String msgType, String contentJson) {
                replies.add(messageId + "|" + msgType + "|" + contentJson);
                return "om_reply_1";
            }

            @Override
            public String createMessage(String receiveIdType, String receiveId, String msgType, String contentJson) {
                creates.add(receiveIdType + "|" + receiveId + "|" + msgType + "|" + contentJson);
                return "om_create_1";
            }
        };

        try (ChannelMessageBus bus = new ChannelMessageBus()) {
            List<InboundMessage> received = new ArrayList<>();
            bus.subscribeInbound(received::add);

            FeishuStreamChannel channel = new FeishuStreamChannel(bus, stubTransport);
            channel.start(Map.of(
                    "app_id", "cli_test_01",
                    "app_secret", "fs-super-secret",
                    "allowed_users", "ou_allowed_1"));
            assertTrue(channel.isRunning());
            assertEquals("feishu", channel.provider());
            Map<String, Object> snapshot = channel.statusSnapshot();
            assertEquals("feishu", snapshot.get("provider"));
            assertEquals(true, snapshot.get("running"));
            assertEquals(true, snapshot.get("restricted_allowlist"));
            assertFalse(snapshot.toString().contains("fs-super-secret"));

            // Non-allowlisted sender is blocked
            capturedListener
                    .get()
                    .accept(buildTextEvent(
                            "om_blocked", "oc_chat_1", "p2p", "ou_blocked", "{\"text\":\"hello\"}", null, null, null));
            assertTrue(received.isEmpty());

            // Group message cleans @_user_1 placeholder while preserving @ops-oncall
            MentionEvent botMention = new MentionEvent();
            botMention.setKey("@_user_1");
            botMention.setName("Waker");
            capturedListener
                    .get()
                    .accept(buildTextEvent(
                            "om_grp_1",
                            "oc_group_1",
                            "group",
                            "ou_allowed_1",
                            "{\"text\":\"@_user_1 @ops-oncall 检查告警\"}",
                            "omt_thread_9",
                            "om_parent_0",
                            new MentionEvent[] {botMention}));

            assertEquals(1, received.size());
            InboundMessage groupInbound = received.getFirst();
            assertEquals("feishu", groupInbound.channelType());
            assertEquals("om_grp_1", groupInbound.messageId());
            assertEquals("oc_group_1", groupInbound.externalChatId());
            assertEquals("ou_allowed_1", groupInbound.externalUserId());
            assertEquals("@ops-oncall 检查告警", groupInbound.text());
            assertEquals(InboundMessageType.CHAT, groupInbound.messageType());
            assertTrue(groupInbound.groupChat());
            assertEquals("om_parent_0", groupInbound.replyToMessageId());
            assertEquals("omt_thread_9", groupInbound.metadata().get("thread_id"));

            // Direct /connect message is classified as CONNECT
            capturedListener
                    .get()
                    .accept(buildTextEvent(
                            "om_dm_1",
                            "oc_dm_1",
                            "p2p",
                            "ou_allowed_1",
                            "{\"text\":\"/connect bind-code-123\"}",
                            null,
                            null,
                            null));
            assertEquals(2, received.size());
            InboundMessage dmInbound = received.get(1);
            assertFalse(dmInbound.groupChat());
            assertEquals(InboundMessageType.CONNECT, dmInbound.messageType());
            assertNull(dmInbound.replyToMessageId());

            // Outbound reply uses replyMessage API when replyToMessageId is present
            String replyReceipt = channel.sendWithReceipt(new OutboundMessage(
                    "feishu",
                    "oc_group_1",
                    "ou_allowed_1",
                    "om_grp_1",
                    "# Alert\nAll green",
                    "t-1",
                    List.of(),
                    Map.of()));
            assertEquals("om_reply_1", replyReceipt);
            assertEquals(1, replies.size());
            assertTrue(replies.getFirst().startsWith("om_grp_1|interactive|"));

            // Proactive push uses createMessage API when replyToMessageId is absent
            String createReceipt = channel.sendWithReceipt(new OutboundMessage(
                    "feishu", "oc_group_1", "ou_allowed_1", null, "Daily digest", "t-2", List.of(), Map.of()));
            assertEquals("om_create_1", createReceipt);
            assertEquals(1, creates.size());
            assertTrue(creates.getFirst().startsWith("chat_id|oc_group_1|interactive|"));

            channel.stop();
            assertFalse(channel.isRunning());
        }
    }

    @Test
    void fallsBackToPlainTextWhenInteractiveCardFailsAndSupportsCamelCaseCredentials() {
        AtomicBoolean failInteractive = new AtomicBoolean(true);
        List<String> sentTypes = new ArrayList<>();

        FeishuStreamTransport fallbackTransport = new FeishuStreamTransport() {
            private boolean connected;

            @Override
            public void start(String appId, String appSecret, Consumer<P2MessageReceiveV1> onMessage) {
                assertEquals("cli_camel", appId);
                assertEquals("sec_camel", appSecret);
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
            public String replyMessage(String messageId, String msgType, String contentJson) {
                sentTypes.add(msgType);
                if (failInteractive.get() && "interactive".equals(msgType)) {
                    throw new IllegalStateException("card rejected");
                }
                return "om_plain_fallback";
            }

            @Override
            public String createMessage(String receiveIdType, String receiveId, String msgType, String contentJson) {
                sentTypes.add(msgType);
                return "om_created";
            }
        };

        try (ChannelMessageBus bus = new ChannelMessageBus()) {
            FeishuStreamChannel channel = new FeishuStreamChannel(bus, fallbackTransport);
            channel.start(Map.of("appId", "cli_camel", "appSecret", "sec_camel"));
            assertTrue(channel.isRunning());

            String receipt = channel.sendWithReceipt(new OutboundMessage(
                    "feishu", "oc_1", "ou_1", "om_orig", "**Bold** message", "t-1", List.of(), Map.of()));
            assertEquals("om_plain_fallback", receipt);
            assertEquals(List.of("interactive", "text"), sentTypes);
        }
    }

    private static P2MessageReceiveV1 buildTextEvent(
            String messageId,
            String chatId,
            String chatType,
            String senderOpenId,
            String contentJson,
            String threadId,
            String parentId,
            MentionEvent[] mentions) {
        UserId userId = new UserId();
        userId.setOpenId(senderOpenId);
        EventSender sender = new EventSender();
        sender.setSenderId(userId);
        sender.setSenderType("user");
        sender.setTenantKey("tenant-1");

        EventMessage message = new EventMessage();
        message.setMessageId(messageId);
        message.setChatId(chatId);
        message.setChatType(chatType);
        message.setMessageType("text");
        message.setContent(contentJson);
        message.setThreadId(threadId);
        message.setParentId(parentId);
        message.setMentions(mentions);

        P2MessageReceiveV1Data data = new P2MessageReceiveV1Data();
        data.setSender(sender);
        data.setMessage(message);

        P2MessageReceiveV1 event = new P2MessageReceiveV1();
        event.setEvent(data);
        return event;
    }
}
