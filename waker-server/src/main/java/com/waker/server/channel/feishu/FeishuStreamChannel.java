package com.waker.server.channel.feishu;

import com.fasterxml.jackson.databind.JsonNode;
import com.lark.oapi.service.im.v1.model.EventMessage;
import com.lark.oapi.service.im.v1.model.EventSender;
import com.lark.oapi.service.im.v1.model.MentionEvent;
import com.lark.oapi.service.im.v1.model.P2MessageReceiveV1;
import com.lark.oapi.service.im.v1.model.P2MessageReceiveV1Data;
import com.lark.oapi.service.im.v1.model.UserId;
import com.waker.common.json.JsonUtils;
import com.waker.server.channel.bus.ChannelMessageBus;
import com.waker.server.channel.bus.InboundMessage;
import com.waker.server.channel.bus.InboundMessageType;
import com.waker.server.channel.bus.OutboundMessage;
import com.waker.server.channel.core.ChannelAdapter;
import com.waker.server.channel.policy.ChannelAllowedUsers;
import com.waker.server.channel.policy.ChannelCommands;
import java.time.Instant;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.concurrent.locks.ReentrantLock;
import java.util.regex.Pattern;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * Feishu / Lark WebSocket long-connection channel adapter (no public IP required).
 *
 * <p>Cleans Feishu's {@code @_user_N} placeholder tokens from group messages while preserving explicit
 * {@code @employee} mentions for Waker digital employee routing. Never logs {@code app_secret}.
 */
public final class FeishuStreamChannel implements ChannelAdapter {

    public static final String PROVIDER = "feishu";
    private static final Logger log = LoggerFactory.getLogger(FeishuStreamChannel.class);
    private static final Pattern FEISHU_MENTION_PLACEHOLDER = Pattern.compile("@_user_\\d+\\s*");

    private final ChannelMessageBus bus;
    private final FeishuStreamTransport transport;
    private final ReentrantLock lock = new ReentrantLock();
    private volatile ChannelAllowedUsers allowedUsers = ChannelAllowedUsers.allowAll();
    private volatile boolean running;
    private volatile String lastError;

    public FeishuStreamChannel(ChannelMessageBus bus) {
        this(bus, new FeishuStreamTransport.SdkTransport());
    }

    public FeishuStreamChannel(ChannelMessageBus bus, FeishuStreamTransport transport) {
        this.bus = Objects.requireNonNull(bus, "bus must not be null");
        this.transport = Objects.requireNonNull(transport, "transport must not be null");
    }

    @Override
    public String provider() {
        return PROVIDER;
    }

    @Override
    public void start(Map<String, Object> runtimeConfig) {
        lock.lock();
        try {
            if (running) {
                return;
            }
            String appId = firstNonBlank(stringVal(runtimeConfig, "app_id"), stringVal(runtimeConfig, "appId"));
            String appSecret =
                    firstNonBlank(stringVal(runtimeConfig, "app_secret"), stringVal(runtimeConfig, "appSecret"));
            if (appId.isEmpty() || appSecret.isEmpty()) {
                lastError = "Missing Feishu app_id or app_secret";
                log.warn("Feishu channel start skipped: missing required credentials");
                return;
            }
            Object rawAllowed = runtimeConfig == null
                    ? null
                    : runtimeConfig.containsKey("allowed_users")
                            ? runtimeConfig.get("allowed_users")
                            : runtimeConfig.get("allowedUsers");
            this.allowedUsers = ChannelAllowedUsers.parse(rawAllowed);
            transport.start(appId, appSecret, this::onMessageReceive);
            this.running = true;
            this.lastError = null;
            log.info("Feishu WebSocket channel started (restrictedAllowlist={})", allowedUsers.isRestricted());
        } catch (Exception ex) {
            this.running = false;
            this.lastError = ex.getClass().getSimpleName();
            log.error("Failed to start Feishu WebSocket channel", ex);
        } finally {
            lock.unlock();
        }
    }

    @Override
    public void stop() {
        lock.lock();
        try {
            running = false;
            transport.stop();
        } finally {
            lock.unlock();
        }
    }

    @Override
    public boolean isRunning() {
        return running && transport.isConnected();
    }

    /**
     * Handles an incoming Feishu {@code im.message.receive_v1} event (invoked by WebSocket SDK or directly in tests).
     */
    public void onMessageReceive(P2MessageReceiveV1 event) {
        if (event == null || event.getEvent() == null) {
            return;
        }
        P2MessageReceiveV1Data data = event.getEvent();
        EventSender sender = data.getSender();
        EventMessage msg = data.getMessage();
        if (sender == null || msg == null) {
            return;
        }
        if ("app".equalsIgnoreCase(safeTrim(sender.getSenderType()))) {
            log.debug("Ignoring Feishu message sent by app/bot");
            return;
        }

        UserId userIdObj = sender.getSenderId();
        String openId = userIdObj == null ? "" : safeTrim(userIdObj.getOpenId());
        String userId = userIdObj == null ? "" : safeTrim(userIdObj.getUserId());
        String unionId = userIdObj == null ? "" : safeTrim(userIdObj.getUnionId());
        String senderId = firstNonBlank(openId, firstNonBlank(userId, unionId));
        if (senderId.isEmpty()) {
            log.debug("Ignoring Feishu message without sender open_id/user_id/union_id");
            return;
        }
        if (!isSenderAllowed(openId, userId, unionId)) {
            log.info("Blocked Feishu message from non-allowlisted senderId={}", senderId);
            return;
        }

        String rawText = extractText(msg);
        String cleanedText = cleanMentionPlaceholders(rawText, msg.getMentions());
        if (cleanedText.isBlank()) {
            return;
        }

        String chatId = firstNonBlank(msg.getChatId(), senderId);
        String chatType = safeTrim(msg.getChatType()).toLowerCase(Locale.ROOT);
        boolean isGroup = "group".equals(chatType);
        String messageId = firstNonBlank(msg.getMessageId(), "fs-" + System.nanoTime());
        String threadId = safeTrim(msg.getThreadId());
        String replyToMessageId = firstNonBlank(msg.getParentId(), msg.getRootId());

        String stripped = ChannelCommands.stripLeadingMentions(cleanedText).trim();
        InboundMessageType type;
        if (ChannelCommands.extractConnectCode(cleanedText).isPresent()) {
            type = InboundMessageType.CONNECT;
        } else if (ChannelCommands.isKnownCommand(stripped)) {
            type = InboundMessageType.COMMAND;
        } else {
            type = InboundMessageType.CHAT;
        }

        Map<String, Object> metadata = new LinkedHashMap<>();
        if (!chatType.isEmpty()) {
            metadata.put("chat_type", chatType);
        }
        String messageType = safeTrim(msg.getMessageType());
        if (!messageType.isEmpty()) {
            metadata.put("message_type", messageType);
        }
        if (!threadId.isEmpty()) {
            metadata.put("thread_id", threadId);
        }
        if (msg.getRootId() != null && !msg.getRootId().isBlank()) {
            metadata.put("root_id", msg.getRootId().trim());
        }
        if (msg.getParentId() != null && !msg.getParentId().isBlank()) {
            metadata.put("parent_id", msg.getParentId().trim());
        }
        if (!replyToMessageId.isEmpty()) {
            metadata.put("reply_to_message_id", replyToMessageId);
        }
        if (sender.getTenantKey() != null && !sender.getTenantKey().isBlank()) {
            metadata.put("tenant_key", sender.getTenantKey().trim());
        }
        if (!openId.isEmpty()) {
            metadata.put("sender_open_id", openId);
        }
        if (!userId.isEmpty()) {
            metadata.put("sender_user_id", userId);
        }
        if (msg.getMentions() != null && msg.getMentions().length > 0) {
            metadata.put("mentions_count", msg.getMentions().length);
        }

        InboundMessage inbound = new InboundMessage(
                PROVIDER,
                messageId,
                chatId,
                senderId,
                senderId,
                cleanedText,
                type,
                isGroup,
                replyToMessageId.isEmpty() ? null : replyToMessageId,
                List.of(),
                metadata,
                Instant.now());
        bus.publishInbound(inbound);
    }

    @Override
    public void send(OutboundMessage message) {
        sendWithReceipt(message);
    }

    @Override
    public String sendWithReceipt(OutboundMessage message) {
        if (message == null) {
            throw new IllegalStateException("Feishu outbound message must not be null");
        }
        String replyToMessageId = safeTrim(message.replyToMessageId());
        String chatId = safeTrim(message.externalChatId());
        String userId = safeTrim(message.externalUserId());
        if (replyToMessageId.isEmpty() && chatId.isEmpty() && userId.isEmpty()) {
            throw new IllegalStateException(
                    "No Feishu replyToMessageId/externalChatId/externalUserId available for outbound message");
        }

        String title = stringVal(message.metadata(), "title");
        List<String> cardChunks = FeishuMarkdownAdapter.toInteractiveCardChunks(message.text(), title);
        List<String> plainChunks =
                FeishuMarkdownAdapter.splitChunks(FeishuMarkdownAdapter.toPlainText(message.text()), 3500);

        String lastReceipt = "";
        for (int i = 0; i < cardChunks.size(); i++) {
            String cardJson = cardChunks.get(i);
            String plainFallback = i < plainChunks.size() ? plainChunks.get(i) : message.text();
            boolean useReply = i == 0 && !replyToMessageId.isEmpty();
            String receipt = deliverWithFallback(useReply, replyToMessageId, chatId, userId, cardJson, plainFallback);
            if (receipt == null || receipt.isBlank()) {
                throw new IllegalStateException("Feishu returned empty delivery receipt");
            }
            lastReceipt = receipt;
        }
        if (lastReceipt.isBlank()) {
            throw new IllegalStateException("Feishu returned empty delivery receipt");
        }
        return lastReceipt;
    }

    @Override
    public Map<String, Object> statusSnapshot() {
        Map<String, Object> snapshot = new LinkedHashMap<>();
        snapshot.put("provider", PROVIDER);
        snapshot.put("running", isRunning());
        snapshot.put("restricted_allowlist", allowedUsers.isRestricted());
        if (lastError != null) {
            snapshot.put("last_error", lastError);
        }
        return snapshot;
    }

    private String deliverWithFallback(
            boolean useReply,
            String replyToMessageId,
            String chatId,
            String userId,
            String cardJson,
            String plainFallback) {
        try {
            return dispatchPayload(useReply, replyToMessageId, chatId, userId, "interactive", cardJson);
        } catch (Exception ex) {
            log.warn("Feishu interactive card delivery failed, falling back to plain text: {}", ex.getMessage());
            try {
                String textJson = FeishuMarkdownAdapter.toPlainTextContentJson(plainFallback);
                return dispatchPayload(useReply, replyToMessageId, chatId, userId, "text", textJson);
            } catch (Exception fallbackEx) {
                throw new IllegalStateException(
                        "Failed to send Feishu plain-text fallback chatId=" + chatId + ": " + fallbackEx.getMessage(),
                        fallbackEx);
            }
        }
    }

    private String dispatchPayload(
            boolean useReply, String replyToMessageId, String chatId, String userId, String msgType, String contentJson)
            throws Exception {
        if (useReply) {
            return transport.replyMessage(replyToMessageId, msgType, contentJson);
        }
        String receiveId = !chatId.isEmpty() ? chatId : userId;
        String receiveIdType = resolveReceiveIdType(receiveId, !chatId.isEmpty());
        return transport.createMessage(receiveIdType, receiveId, msgType, contentJson);
    }

    private static String resolveReceiveIdType(String receiveId, boolean fromChatId) {
        if (receiveId.startsWith("oc_")) {
            return "chat_id";
        }
        if (receiveId.startsWith("ou_")) {
            return "open_id";
        }
        if (receiveId.startsWith("on_")) {
            return "union_id";
        }
        return fromChatId ? "chat_id" : "user_id";
    }

    private boolean isSenderAllowed(String openId, String userId, String unionId) {
        if (!allowedUsers.isRestricted()) {
            return true;
        }
        return (!openId.isEmpty() && allowedUsers.isAllowed(openId))
                || (!userId.isEmpty() && allowedUsers.isAllowed(userId))
                || (!unionId.isEmpty() && allowedUsers.isAllowed(unionId));
    }

    private static String extractText(EventMessage msg) {
        String content = msg.getContent();
        if (content == null || content.isBlank()) {
            return "";
        }
        String messageType = safeTrim(msg.getMessageType()).toLowerCase(Locale.ROOT);
        if (messageType.isEmpty() || "text".equals(messageType)) {
            try {
                JsonNode root = JsonUtils.readTree(content);
                if (root.has("text") && !root.get("text").isNull()) {
                    return root.get("text").asText("");
                }
            } catch (Exception ignored) {
                return content;
            }
            return "";
        }
        if ("post".equals(messageType)) {
            return extractPostText(content);
        }
        return "";
    }

    private static String extractPostText(String contentJson) {
        try {
            JsonNode root = JsonUtils.readTree(contentJson);
            JsonNode postNode = root.has("content") ? root : firstLocalePost(root);
            if (postNode == null || !postNode.isObject()) {
                return "";
            }
            StringBuilder sb = new StringBuilder();
            String title = postNode.path("title").asText("").trim();
            if (!title.isEmpty()) {
                sb.append(title);
            }
            JsonNode paragraphs = postNode.path("content");
            if (paragraphs.isArray()) {
                for (JsonNode paragraph : paragraphs) {
                    if (!paragraph.isArray()) {
                        continue;
                    }
                    StringBuilder line = new StringBuilder();
                    for (JsonNode node : paragraph) {
                        String text = node.path("text").asText("");
                        if (!text.isEmpty()) {
                            line.append(text);
                        }
                    }
                    String trimmed = line.toString().trim();
                    if (!trimmed.isEmpty()) {
                        if (!sb.isEmpty()) {
                            sb.append('\n');
                        }
                        sb.append(trimmed);
                    }
                }
            }
            return sb.toString().trim();
        } catch (Exception ignored) {
            return "";
        }
    }

    private static JsonNode firstLocalePost(JsonNode root) {
        if (root == null || !root.isObject()) {
            return null;
        }
        if (root.has("zh_cn")) {
            return root.get("zh_cn");
        }
        if (root.has("en_us")) {
            return root.get("en_us");
        }
        var entries = root.properties().iterator();
        return entries.hasNext() ? entries.next().getValue() : null;
    }

    static String cleanMentionPlaceholders(String text, MentionEvent[] mentions) {
        if (text == null || text.isBlank()) {
            return "";
        }
        String cleaned = text;
        if (mentions != null) {
            for (MentionEvent mention : mentions) {
                if (mention == null
                        || mention.getKey() == null
                        || mention.getKey().isBlank()) {
                    continue;
                }
                cleaned = cleaned.replace(mention.getKey(), "");
            }
        }
        cleaned = FEISHU_MENTION_PLACEHOLDER.matcher(cleaned).replaceAll("");
        return cleaned.replaceAll("[ \\t]{2,}", " ").trim();
    }

    private static String stringVal(Map<String, Object> map, String key) {
        if (map == null) {
            return "";
        }
        Object v = map.get(key);
        return v == null ? "" : v.toString().trim();
    }

    private static String safeTrim(String value) {
        return value == null ? "" : value.trim();
    }

    private static String firstNonBlank(String a, String b) {
        if (a != null && !a.isBlank()) {
            return a.trim();
        }
        return b == null ? "" : b.trim();
    }
}
