package com.waker.storage.channel;

import java.time.Instant;

/**
 * Persistent mapping from an IM chat/user to a Waker thread, AgentScope {@code sessionId}, and digital employee
 * ({@code channel_thread_bindings}).
 */
public record ChannelThreadBindingRecord(
        String id,
        String userId,
        String channelType,
        String externalChatId,
        String externalUserId,
        String threadId,
        String sessionId,
        String employeeId,
        String metadataJson,
        Instant createdAt,
        Instant updatedAt) {}
