package com.waker.storage.lark;

import java.time.Instant;

/**
 * Audit record of one incoming Feishu/Lark message handled by the personal auto-reply assistant.
 *
 * <p>{@code status}: {@code draft}, {@code sent}, {@code skipped}, {@code failed}, {@code discarded}, or
 * {@code sending} (transient CAS lock while a draft is being sent).
 */
public record LarkAutoReplyLogRecord(
        String id,
        String userId,
        String eventKey,
        String chatId,
        String messageId,
        String senderOpenId,
        String senderName,
        String incomingText,
        String replyText,
        String status,
        String detail,
        Instant createdAt,
        Instant updatedAt) {

    public static final String STATUS_DRAFT = "draft";
    public static final String STATUS_SENDING = "sending";
    public static final String STATUS_SENT = "sent";
    public static final String STATUS_SKIPPED = "skipped";
    public static final String STATUS_FAILED = "failed";
    public static final String STATUS_DISCARDED = "discarded";

    public LarkAutoReplyLogRecord {
        chatId = chatId == null ? "" : chatId;
        messageId = messageId == null ? "" : messageId;
        senderOpenId = senderOpenId == null ? "" : senderOpenId;
        senderName = senderName == null ? "" : senderName;
        incomingText = incomingText == null ? "" : incomingText;
        replyText = replyText == null ? "" : replyText;
        detail = detail == null ? "" : detail;
    }

    public LarkAutoReplyLogRecord withStatus(String nextStatus, String nextReplyText, String nextDetail, Instant now) {
        return new LarkAutoReplyLogRecord(
                id,
                userId,
                eventKey,
                chatId,
                messageId,
                senderOpenId,
                senderName,
                incomingText,
                nextReplyText == null ? replyText : nextReplyText,
                nextStatus,
                nextDetail == null ? detail : nextDetail,
                createdAt,
                now);
    }
}
