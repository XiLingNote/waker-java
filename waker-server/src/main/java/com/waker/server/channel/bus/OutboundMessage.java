package com.waker.server.channel.bus;

import java.util.List;
import java.util.Map;

/**
 * Normalized outbound reply or proactive briefing dispatched to an IM channel adapter.
 */
public record OutboundMessage(
        String channelType,
        String externalChatId,
        String externalUserId,
        String replyToMessageId,
        String text,
        String threadId,
        List<ChannelAttachment> attachments,
        Map<String, Object> metadata) {

    public OutboundMessage {
        attachments = attachments == null ? List.of() : List.copyOf(attachments);
        metadata = metadata == null ? Map.of() : Map.copyOf(metadata);
        text = text == null ? "" : text;
    }
}
