package com.waker.storage.channel;

import java.util.List;
import java.util.Optional;

/**
 * Repository contract for IM channel-to-thread/session bindings ({@code channel_thread_bindings}).
 */
public interface ChannelThreadBindingRepository {

    ChannelThreadBindingRecord upsert(
            String userId,
            String channelType,
            String externalChatId,
            String externalUserId,
            String threadId,
            String sessionId,
            String employeeId,
            String metadataJson);

    default ChannelThreadBindingRecord upsert(
            String userId,
            String channelType,
            String externalChatId,
            String externalUserId,
            String threadId,
            String metadataJson) {
        return upsert(
                userId,
                channelType,
                externalChatId,
                externalUserId,
                threadId,
                threadId,
                "general-assistant",
                metadataJson);
    }

    Optional<ChannelThreadBindingRecord> findByChannelAndExternal(
            String channelType, String externalChatId, String externalUserId);

    Optional<ChannelThreadBindingRecord> findBySessionId(String sessionId);

    List<ChannelThreadBindingRecord> listByChannelAndChat(String channelType, String externalChatId);

    Optional<ChannelThreadBindingRecord> findLatestByChannelAndChat(String channelType, String externalChatId);

    Optional<ChannelThreadBindingRecord> findLatestByUserAndChannel(String userId, String channelType);

    List<ChannelThreadBindingRecord> listByUser(String userId);

    int deleteByChannelAndUser(String channelType, String externalUserId);
}
