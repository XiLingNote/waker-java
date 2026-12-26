package com.waker.server.channel.dingtalk;

import com.dingtalk.open.app.api.models.bot.ChatbotMessage;
import com.dingtalk.open.app.api.models.bot.MessageContent;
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
import java.util.Map;
import java.util.Objects;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.locks.ReentrantLock;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * DingTalk Stream Push channel adapter (no public IP required).
 *
 * <p>Preserves {@code @mention} tokens (such as {@code @ops-oncall}) in inbound text so the Waker channel router can
 * dispatch tasks directly to the mentioned digital employee. Never logs {@code client_secret}.
 */
public final class DingTalkStreamChannel implements ChannelAdapter {

    public static final String PROVIDER = "dingtalk";
    private static final Logger log = LoggerFactory.getLogger(DingTalkStreamChannel.class);

    private final ChannelMessageBus bus;
    private final DingTalkStreamTransport transport;
    private final ReentrantLock lock = new ReentrantLock();
    private final Map<String, String> sessionWebhooks = new ConcurrentHashMap<>();
    private volatile ChannelAllowedUsers allowedUsers = ChannelAllowedUsers.allowAll();
    private volatile String clientId = "";
    private volatile String clientSecret = "";
    private volatile boolean running;
    private volatile String lastError;

    public DingTalkStreamChannel(ChannelMessageBus bus) {
        this(bus, new DingTalkStreamTransport.SdkTransport());
    }

    public DingTalkStreamChannel(ChannelMessageBus bus, DingTalkStreamTransport transport) {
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
            String clientId = stringVal(runtimeConfig, "client_id");
            String clientSecret = stringVal(runtimeConfig, "client_secret");
            if (clientId.isEmpty() || clientSecret.isEmpty()) {
                lastError = "Missing DingTalk client_id or client_secret";
                log.warn("DingTalk channel start skipped: missing required credentials");
                return;
            }
            this.allowedUsers =
                    ChannelAllowedUsers.parse(runtimeConfig == null ? null : runtimeConfig.get("allowed_users"));
            transport.start(clientId, clientSecret, this::onChatbotMessage);
            this.clientId = clientId;
            this.clientSecret = clientSecret;
            this.running = true;
            this.lastError = null;
            log.info("DingTalk Stream channel started (restrictedAllowlist={})", allowedUsers.isRestricted());
        } catch (Exception ex) {
            this.clientId = "";
            this.clientSecret = "";
            this.running = false;
            this.lastError = ex.getClass().getSimpleName();
            log.error("Failed to start DingTalk Stream channel", ex);
        } finally {
            lock.unlock();
        }
    }

    @Override
    public void stop() {
        lock.lock();
        try {
            running = false;
            clientId = "";
            clientSecret = "";
            transport.stop();
            sessionWebhooks.clear();
        } finally {
            lock.unlock();
        }
    }

    @Override
    public boolean isRunning() {
        return running && transport.isConnected();
    }

    /**
     * Handles an incoming DingTalk bot message (invoked by Stream SDK or directly in tests).
     * Preserves raw text including {@code @employee} mentions for downstream employee routing.
     */
    public void onChatbotMessage(ChatbotMessage msg) {
        onChatbotMessage(msg, null);
    }

    /**
     * Handles an incoming DingTalk bot message with an optional {@code replyToMessageId} (quote reply).
     */
    public void onChatbotMessage(ChatbotMessage msg, String replyToMessageId) {
        if (msg == null) {
            return;
        }
        String senderId = firstNonBlank(msg.getSenderStaffId(), msg.getSenderId());
        if (senderId.isEmpty()) {
            log.debug("Ignoring DingTalk message without senderStaffId/senderId");
            return;
        }
        if (!allowedUsers.isAllowed(senderId)) {
            log.info("Blocked DingTalk message from non-allowlisted staffId={}", senderId);
            return;
        }

        String rawText = extractText(msg);
        if (rawText.isBlank()) {
            return;
        }
        String stripped = ChannelCommands.stripLeadingMentions(rawText).trim();

        String conversationId = firstNonBlank(msg.getConversationId(), senderId);
        boolean isGroup = "2".equals(String.valueOf(msg.getConversationType()).trim());
        String webhook = msg.getSessionWebhook();
        if (webhook != null && !webhook.isBlank()) {
            sessionWebhooks.put(conversationId, webhook);
        }

        InboundMessageType type;
        if (ChannelCommands.extractConnectCode(rawText).isPresent()) {
            type = InboundMessageType.CONNECT;
        } else if (ChannelCommands.isKnownCommand(stripped)) {
            type = InboundMessageType.COMMAND;
        } else {
            type = InboundMessageType.CHAT;
        }

        Map<String, Object> metadata = new LinkedHashMap<>();
        if (webhook != null && !webhook.isBlank()) {
            metadata.put("session_webhook", webhook);
        }
        if (msg.getSenderCorpId() != null) {
            metadata.put("corp_id", msg.getSenderCorpId());
        }
        if (msg.getConversationTitle() != null) {
            metadata.put("workspace_name", msg.getConversationTitle());
        }
        if (msg.getChatbotUserId() != null && !msg.getChatbotUserId().isBlank()) {
            metadata.put("chatbot_user_id", msg.getChatbotUserId());
        }
        if (msg.getAtUsers() != null && !msg.getAtUsers().isEmpty()) {
            metadata.put("at_users_count", msg.getAtUsers().size());
        }
        if (replyToMessageId != null && !replyToMessageId.isBlank()) {
            metadata.put("reply_to_message_id", replyToMessageId.trim());
        }

        InboundMessage inbound = new InboundMessage(
                PROVIDER,
                firstNonBlank(msg.getMsgId(), "dt-" + System.nanoTime()),
                conversationId,
                senderId,
                firstNonBlank(msg.getSenderNick(), senderId),
                rawText,
                type,
                isGroup,
                replyToMessageId,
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
            throw new IllegalStateException("DingTalk outbound message must not be null");
        }
        String webhook = stringVal(message.metadata(), "session_webhook");
        if (webhook.isEmpty()) {
            webhook = sessionWebhooks.getOrDefault(message.externalChatId(), "");
        }
        boolean preferOpenApi = boolVal(message.metadata(), "prefer_openapi");
        boolean explicitTarget = boolVal(message.metadata(), "explicit_target");
        String targetType = stringVal(message.metadata(), "target_type");
        String title = stringVal(message.metadata(), "title");
        if (title.isEmpty()) {
            title = "Waker";
        }
        String adapted = DingTalkMarkdownAdapter.adapt(message.text());

        String currentClientId = this.clientId;
        String currentClientSecret = this.clientSecret;
        boolean hasCredentials = !currentClientId.isEmpty() && !currentClientSecret.isEmpty();
        if (transport.supportsOpenApi() && (preferOpenApi || explicitTarget) && !hasCredentials) {
            throw new IllegalStateException("DingTalk OpenAPI credentials are not initialized");
        }
        boolean useOpenApi =
                transport.supportsOpenApi() && hasCredentials && (preferOpenApi || explicitTarget || webhook.isEmpty());

        if (useOpenApi) {
            String externalUserId = safeTrim(message.externalUserId());
            String externalChatId = safeTrim(message.externalChatId());
            try {
                String receipt;
                if ("group".equalsIgnoreCase(targetType) || (externalUserId.isEmpty() && !externalChatId.isEmpty())) {
                    if (externalChatId.isEmpty()) {
                        throw new IllegalStateException(
                                "Missing DingTalk openConversationId for group OpenAPI delivery");
                    }
                    receipt = transport.sendOpenApiGroupMarkdownWithReceipt(
                            currentClientId, currentClientSecret, externalChatId, title, adapted);
                } else if (!externalUserId.isEmpty()) {
                    receipt = transport.sendOpenApiUserMarkdownWithReceipt(
                            currentClientId, currentClientSecret, externalUserId, title, adapted);
                } else {
                    throw new IllegalStateException(
                            "No DingTalk target (externalUserId or openConversationId) available for OpenAPI delivery");
                }
                if (receipt == null || receipt.isBlank()) {
                    throw new IllegalStateException("DingTalk OpenAPI returned empty delivery receipt");
                }
                return receipt;
            } catch (RuntimeException ex) {
                throw ex;
            } catch (Exception ex) {
                throw new IllegalStateException("Failed to send DingTalk OpenAPI message: " + ex.getMessage(), ex);
            }
        }

        if (webhook.isEmpty()) {
            throw new IllegalStateException(
                    "No DingTalk sessionWebhook available for chatId=" + message.externalChatId());
        }
        try {
            String receipt = transport.sendWebhookMarkdownWithReceipt(webhook, title, adapted);
            if (receipt == null || receipt.isBlank()) {
                throw new IllegalStateException("DingTalk sessionWebhook returned empty delivery receipt");
            }
            return receipt;
        } catch (RuntimeException ex) {
            throw ex;
        } catch (Exception ex) {
            throw new IllegalStateException(
                    "Failed to send DingTalk reply chatId=" + message.externalChatId() + ": " + ex.getMessage(), ex);
        }
    }

    public boolean hasSessionWebhook(String externalChatId) {
        if (externalChatId == null || externalChatId.isBlank()) {
            return false;
        }
        return sessionWebhooks.containsKey(externalChatId.trim());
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

    private static String extractText(ChatbotMessage msg) {
        if (msg.getText() != null) {
            if (msg.getText().getContent() != null
                    && !msg.getText().getContent().isBlank()) {
                return msg.getText().getContent();
            }
            if (msg.getText().getText() != null && !msg.getText().getText().isBlank()) {
                return msg.getText().getText();
            }
        }
        if (msg.getContent() != null) {
            if (msg.getContent().getContent() != null
                    && !msg.getContent().getContent().isBlank()) {
                return msg.getContent().getContent();
            }
            if (msg.getContent().getText() != null
                    && !msg.getContent().getText().isBlank()) {
                return msg.getContent().getText();
            }
            String richText = extractRichText(msg.getContent());
            if (!richText.isBlank()) {
                return richText;
            }
        }
        return "";
    }

    private static String extractRichText(MessageContent content) {
        if (content.getRichText() == null || content.getRichText().isEmpty()) {
            return "";
        }
        StringBuilder sb = new StringBuilder();
        for (MessageContent part : content.getRichText()) {
            if (part == null) {
                continue;
            }
            String piece = part.getText() != null ? part.getText() : part.getContent();
            if (piece != null && !piece.isBlank()) {
                if (!sb.isEmpty()) {
                    sb.append(' ');
                }
                sb.append(piece.trim());
            }
        }
        return sb.toString();
    }

    private static String stringVal(Map<String, Object> map, String key) {
        if (map == null) {
            return "";
        }
        Object v = map.get(key);
        return v == null ? "" : v.toString().trim();
    }

    private static boolean boolVal(Map<String, Object> map, String key) {
        if (map == null) {
            return false;
        }
        Object v = map.get(key);
        if (v instanceof Boolean b) {
            return b;
        }
        return v != null && "true".equalsIgnoreCase(v.toString().trim());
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
