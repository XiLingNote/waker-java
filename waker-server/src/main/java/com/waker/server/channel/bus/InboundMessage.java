package com.waker.server.channel.bus;

import java.time.Instant;
import java.util.List;
import java.util.Map;

/**
 * Normalized inbound message received from any IM channel adapter.
 */
public record InboundMessage(
        String channelType,
        String messageId,
        String externalChatId,
        String externalUserId,
        String senderName,
        String text,
        InboundMessageType messageType,
        boolean groupChat,
        String replyToMessageId,
        List<ChannelAttachment> attachments,
        Map<String, Object> metadata,
        Instant receivedAt) {

    public InboundMessage {
        attachments = attachments == null ? List.of() : List.copyOf(attachments);
        metadata = metadata == null ? Map.of() : Map.copyOf(metadata);
        receivedAt = receivedAt == null ? Instant.now() : receivedAt;
        text = text == null ? "" : text;
        replyToMessageId = (replyToMessageId == null || replyToMessageId.isBlank()) ? null : replyToMessageId.trim();
    }

    public InboundMessage(
            String channelType,
            String messageId,
            String externalChatId,
            String externalUserId,
            String senderName,
            String text,
            InboundMessageType messageType,
            boolean groupChat,
            List<ChannelAttachment> attachments,
            Map<String, Object> metadata,
            Instant receivedAt) {
        this(
                channelType,
                messageId,
                externalChatId,
                externalUserId,
                senderName,
                text,
                messageType,
                groupChat,
                extractReplyTo(metadata),
                attachments,
                metadata,
                receivedAt);
    }

    private static String extractReplyTo(Map<String, Object> metadata) {
        if (metadata == null) {
            return null;
        }
        Object v = metadata.get("reply_to_message_id");
        return v == null || v.toString().isBlank() ? null : v.toString().trim();
    }
}
