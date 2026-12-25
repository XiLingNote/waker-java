package com.waker.storage.scheduler;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.time.Instant;
import java.util.Collection;
import java.util.HexFormat;
import java.util.List;
import java.util.Optional;

/**
 * Repository contract for decoupled notification outbox entries ({@code notification_outbox}) with
 * idempotent deduplication support.
 */
public interface NotificationOutboxRepository {

    void enqueue(NotificationOutboxRecord record);

    /**
     * Atomically enqueues a notification entry if no duplicate exists by primary key {@code id} or
     * by {@code (taskId, channelType, payloadJson)} when {@code taskId} is non-null.
     *
     * @return {@code true} if newly enqueued; {@code false} if deduplicated.
     */
    boolean enqueueIfAbsent(NotificationOutboxRecord record);

    Optional<NotificationOutboxRecord> findById(String id);

    boolean existsByTaskAndChannelAndPayload(String taskId, String channelType, String payloadJson);

    List<NotificationOutboxRecord> listPending(int limit);

    default List<NotificationOutboxRecord> listDispatchable(
            int limit, Collection<String> allowedChannels, int maxRetries, Instant retryFailedBefore) {
        return listPending(limit);
    }

    List<NotificationOutboxRecord> listByTask(String taskId);

    List<NotificationOutboxRecord> listByUser(String userId, int limit);

    int markSent(String id);

    int markFailed(String id, String errorMessage);

    /**
     * Builds a deterministic {@code <= 64}-character outbox ID for atomic idempotency across retries.
     */
    static String deterministicId(String scope, String correlationKey, String channelType) {
        try {
            MessageDigest md = MessageDigest.getInstance("SHA-256");
            String input = (scope == null ? "" : scope)
                    + "\0"
                    + (correlationKey == null ? "" : correlationKey)
                    + "\0"
                    + (channelType == null ? "" : channelType);
            String hex = HexFormat.of().formatHex(md.digest(input.getBytes(StandardCharsets.UTF_8)));
            return "obx_" + hex.substring(0, 60);
        } catch (NoSuchAlgorithmException ex) {
            throw new IllegalStateException("SHA-256 algorithm unavailable", ex);
        }
    }
}
