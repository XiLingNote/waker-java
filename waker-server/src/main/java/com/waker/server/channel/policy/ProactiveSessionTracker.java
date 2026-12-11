package com.waker.server.channel.policy;

import java.time.Instant;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.locks.ReentrantLock;

/**
 * Thread-safe correlation tracker associating outbound proactive IM message IDs, digest IDs, and
 * {@code sessionId}s so user replies automatically resume the exact seeded AgentScope session.
 */
public final class ProactiveSessionTracker {

    private static final int MAX_ENTRIES = 8192;

    public record ProactiveContext(
            String userId,
            String channelType,
            String externalChatId,
            String sessionId,
            String employeeId,
            String digestId,
            String outboundMessageId,
            Instant recordedAt) {}

    private final Map<String, ProactiveContext> byMessageKey = new ConcurrentHashMap<>();
    private final Map<String, ProactiveContext> byDigestId = new ConcurrentHashMap<>();
    private final Map<String, ProactiveContext> bySessionId = new ConcurrentHashMap<>();
    private final ReentrantLock evictionLock = new ReentrantLock();

    public void recordOutbound(
            String channelType,
            String outboundMessageId,
            String userId,
            String externalChatId,
            String sessionId,
            String employeeId,
            String digestId) {
        if (sessionId == null || sessionId.isBlank()) {
            return;
        }
        ProactiveContext ctx = new ProactiveContext(
                userId,
                channelType,
                externalChatId,
                sessionId.trim(),
                employeeId == null || employeeId.isBlank() ? "general-assistant" : employeeId.trim(),
                digestId,
                outboundMessageId,
                Instant.now());
        if (byMessageKey.size() >= MAX_ENTRIES) {
            evictOldest();
        }
        if (outboundMessageId != null && !outboundMessageId.isBlank() && channelType != null) {
            byMessageKey.put(messageKey(channelType, outboundMessageId), ctx);
        }
        if (digestId != null && !digestId.isBlank()) {
            byDigestId.put(digestId.trim(), ctx);
        }
        bySessionId.put(ctx.sessionId(), ctx);
    }

    public Optional<ProactiveContext> findByReplyMessageId(String channelType, String replyToMessageId) {
        if (channelType == null || replyToMessageId == null || replyToMessageId.isBlank()) {
            return Optional.empty();
        }
        return Optional.ofNullable(byMessageKey.get(messageKey(channelType, replyToMessageId)));
    }

    public Optional<ProactiveContext> findByDigestId(String digestId) {
        if (digestId == null || digestId.isBlank()) {
            return Optional.empty();
        }
        return Optional.ofNullable(byDigestId.get(digestId.trim()));
    }

    public Optional<ProactiveContext> findBySessionId(String sessionId) {
        if (sessionId == null || sessionId.isBlank()) {
            return Optional.empty();
        }
        return Optional.ofNullable(bySessionId.get(sessionId.trim()));
    }

    private static String messageKey(String channelType, String messageId) {
        return channelType.trim().toLowerCase() + ":" + messageId.trim();
    }

    private void evictOldest() {
        if (!evictionLock.tryLock()) {
            return;
        }
        try {
            if (byMessageKey.size() < MAX_ENTRIES) {
                return;
            }
            Instant cutoff = Instant.now().minusSeconds(86400);
            byMessageKey.entrySet().removeIf(e -> e.getValue().recordedAt().isBefore(cutoff));
            if (byMessageKey.size() >= MAX_ENTRIES) {
                byMessageKey.clear();
            }
        } finally {
            evictionLock.unlock();
        }
    }
}
