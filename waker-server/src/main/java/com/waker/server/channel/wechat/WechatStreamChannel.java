package com.waker.server.channel.wechat;

import com.waker.server.channel.bus.ChannelMessageBus;
import com.waker.server.channel.bus.InboundMessage;
import com.waker.server.channel.bus.InboundMessageType;
import com.waker.server.channel.bus.OutboundMessage;
import com.waker.server.channel.core.ChannelAdapter;
import com.waker.server.channel.policy.ChannelAllowedUsers;
import com.waker.server.channel.policy.ChannelCommands;
import java.time.Duration;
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
 * WeChat iLink long-polling Stream channel adapter running on a JDK 21 virtual thread.
 *
 * <p>Preserves {@code @mention} tokens for employee routing and never logs {@code bot_token} or {@code context_token}.
 */
public final class WechatStreamChannel implements ChannelAdapter {

    public static final String PROVIDER = "wechat";
    private static final Logger log = LoggerFactory.getLogger(WechatStreamChannel.class);
    private static final Duration DEFAULT_POLL_TIMEOUT = Duration.ofSeconds(35);

    private final ChannelMessageBus bus;
    private final WechatApiClient apiClient;
    private final ReentrantLock lock = new ReentrantLock();
    private final Map<String, String> contextTokens = new ConcurrentHashMap<>();

    private volatile boolean running;
    private volatile Thread pollThread;
    private volatile String baseUrl = WechatApiClient.DEFAULT_BASE_URL;
    private volatile String botToken = "";
    private volatile String cursor = "";
    private volatile ChannelAllowedUsers allowedUsers = ChannelAllowedUsers.allowAll();
    private volatile String lastError;

    public WechatStreamChannel(ChannelMessageBus bus) {
        this(bus, new WechatApiClient.HttpWechatApiClient());
    }

    public WechatStreamChannel(ChannelMessageBus bus, WechatApiClient apiClient) {
        this.bus = Objects.requireNonNull(bus, "bus must not be null");
        this.apiClient = Objects.requireNonNull(apiClient, "apiClient must not be null");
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
            String token = stringVal(runtimeConfig, "bot_token", "");
            if (token.isEmpty()) {
                lastError = "Missing WeChat bot_token";
                log.warn("WeChat channel start skipped: missing bot_token");
                return;
            }
            this.botToken = token;
            this.baseUrl = stringVal(runtimeConfig, "base_url", WechatApiClient.DEFAULT_BASE_URL);
            this.allowedUsers =
                    ChannelAllowedUsers.parse(runtimeConfig == null ? null : runtimeConfig.get("allowed_users"));
            this.running = true;
            this.lastError = null;

            boolean autoPoll = runtimeConfig == null || !Boolean.FALSE.equals(runtimeConfig.get("auto_poll"));
            if (autoPoll) {
                this.pollThread = Thread.ofVirtual().name("wechat-ilink-poll").start(this::pollLoop);
            }
            log.info("WeChat iLink Stream channel started (restrictedAllowlist={})", allowedUsers.isRestricted());
        } finally {
            lock.unlock();
        }
    }

    @Override
    public void stop() {
        lock.lock();
        try {
            running = false;
            Thread t = pollThread;
            pollThread = null;
            if (t != null) {
                t.interrupt();
            }
            contextTokens.clear();
        } finally {
            lock.unlock();
        }
    }

    @Override
    public boolean isRunning() {
        return running;
    }

    /**
     * Executes a single long-poll batch (public for deterministic unit testing).
     */
    public void pollOnce() {
        if (!running) {
            return;
        }
        try {
            Map<String, Object> response = apiClient.getUpdates(baseUrl, botToken, cursor, DEFAULT_POLL_TIMEOUT);
            if (response == null) {
                return;
            }
            String nextCursor = stringVal(response, "get_updates_buf", "");
            if (!nextCursor.isEmpty()) {
                this.cursor = nextCursor;
            }
            Object rawMsgs = response.get("msgs");
            if (rawMsgs instanceof List<?> list) {
                for (Object item : list) {
                    if (item instanceof Map<?, ?> rawMap) {
                        handleRawUpdate(rawMap);
                    }
                }
            }
            this.lastError = null;
        } catch (InterruptedException ex) {
            Thread.currentThread().interrupt();
        } catch (Exception ex) {
            this.lastError = ex.getClass().getSimpleName();
            log.warn("WeChat iLink poll iteration failed: {}", ex.getClass().getSimpleName());
        }
    }

    private void pollLoop() {
        while (running && !Thread.currentThread().isInterrupted()) {
            pollOnce();
            if (!running) {
                break;
            }
            if (lastError != null) {
                try {
                    Thread.sleep(3000L);
                } catch (InterruptedException ex) {
                    Thread.currentThread().interrupt();
                    break;
                }
            }
        }
    }

    private void handleRawUpdate(Map<?, ?> msg) {
        String fromUser = stringObj(msg.get("from_user_id"));
        if (fromUser.isEmpty()) {
            return;
        }
        if (!allowedUsers.isAllowed(fromUser)) {
            log.info("Blocked WeChat message from non-allowlisted user={}", fromUser);
            return;
        }
        String groupId = firstNonBlank(stringObj(msg.get("group_id")), stringObj(msg.get("chat_id")));
        boolean isGroup = Boolean.TRUE.equals(msg.get("is_group")) || (!groupId.isEmpty() && !groupId.equals(fromUser));
        String externalChatId = isGroup && !groupId.isEmpty() ? groupId : fromUser;

        String contextToken = stringObj(msg.get("context_token"));
        if (!contextToken.isEmpty()) {
            contextTokens.put(externalChatId, contextToken);
            contextTokens.put(fromUser, contextToken);
        }
        String text = extractTextFromItems(msg.get("item_list"));
        if (text.isBlank()) {
            return;
        }
        String messageId = firstNonBlank(stringObj(msg.get("msg_id")), stringObj(msg.get("client_id")));
        if (messageId.isEmpty()) {
            messageId = "wx-" + System.nanoTime();
        }
        String replyToMessageId =
                firstNonBlank(stringObj(msg.get("reply_to_message_id")), stringObj(msg.get("quote_msg_id")));

        String stripped = ChannelCommands.stripLeadingMentions(text).trim();
        InboundMessageType type;
        if (ChannelCommands.extractConnectCode(text).isPresent()) {
            type = InboundMessageType.CONNECT;
        } else if (ChannelCommands.isKnownCommand(stripped)) {
            type = InboundMessageType.COMMAND;
        } else {
            type = InboundMessageType.CHAT;
        }

        Map<String, Object> metadata = new LinkedHashMap<>();
        metadata.put("from_user_id", fromUser);
        if (!replyToMessageId.isEmpty()) {
            metadata.put("reply_to_message_id", replyToMessageId);
        }

        InboundMessage inbound = new InboundMessage(
                PROVIDER,
                messageId,
                externalChatId,
                fromUser,
                firstNonBlank(stringObj(msg.get("from_user_name")), fromUser),
                text,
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
        if (!running || botToken.isEmpty()) {
            log.warn("WeChat channel is not running; dropping outbound message chatId={}", message.externalChatId());
            return "";
        }
        String toUser = firstNonBlank(stringObj(message.externalChatId()), stringObj(message.externalUserId()));
        String contextToken = contextTokens.getOrDefault(toUser, "");
        if (contextToken.isEmpty() && message.externalUserId() != null) {
            contextToken = contextTokens.getOrDefault(message.externalUserId().trim(), "");
        }
        if (contextToken.isEmpty() && message.metadata() != null) {
            Object metaToken = message.metadata().get("context_token");
            if (metaToken != null) {
                contextToken = metaToken.toString().trim();
            }
        }
        try {
            return apiClient.sendTextMessageWithReceipt(baseUrl, botToken, toUser, contextToken, message.text());
        } catch (InterruptedException ex) {
            Thread.currentThread().interrupt();
            return "";
        } catch (Exception ex) {
            log.error("Failed to send WeChat outbound reply toUser={}", toUser, ex);
            return "";
        }
    }

    @Override
    public Map<String, Object> statusSnapshot() {
        Map<String, Object> snapshot = new LinkedHashMap<>();
        snapshot.put("provider", PROVIDER);
        snapshot.put("running", running);
        snapshot.put("restricted_allowlist", allowedUsers.isRestricted());
        if (lastError != null) {
            snapshot.put("last_error", lastError);
        }
        return snapshot;
    }

    private static String extractTextFromItems(Object itemListObj) {
        if (!(itemListObj instanceof List<?> items)) {
            return "";
        }
        StringBuilder sb = new StringBuilder();
        for (Object item : items) {
            if (item instanceof Map<?, ?> map) {
                Object textItem = map.get("text_item");
                if (textItem instanceof Map<?, ?> ti) {
                    String t = stringObj(ti.get("text"));
                    if (!t.isEmpty()) {
                        if (!sb.isEmpty()) {
                            sb.append('\n');
                        }
                        sb.append(t);
                    }
                }
            }
        }
        return sb.toString();
    }

    private static String stringVal(Map<String, Object> map, String key, String fallback) {
        if (map == null) {
            return fallback;
        }
        String s = stringObj(map.get(key));
        return s.isEmpty() ? fallback : s;
    }

    private static String stringObj(Object value) {
        return value == null ? "" : value.toString().trim();
    }

    private static String firstNonBlank(String a, String b) {
        return !a.isEmpty() ? a : b;
    }
}
