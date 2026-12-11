package com.waker.server.channel.bus;

/**
 * Bidirectional file attachment metadata carried between IM channels and workspace storage.
 */
public record ChannelAttachment(
        String fileName, String mimeType, long sizeBytes, String virtualPath, String localPath, String failedReason) {

    public static ChannelAttachment loaded(
            String fileName, String mimeType, long sizeBytes, String virtualPath, String localPath) {
        return new ChannelAttachment(fileName, mimeType, sizeBytes, virtualPath, localPath, null);
    }

    public static ChannelAttachment failed(String fileName, String reason) {
        return new ChannelAttachment(fileName, "application/octet-stream", 0L, null, null, reason);
    }

    public boolean isFailed() {
        return failedReason != null && !failedReason.isBlank();
    }
}
