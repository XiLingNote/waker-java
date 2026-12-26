package com.waker.storage.scheduler;

import com.waker.common.error.ErrorCode;
import com.waker.common.error.WakerException;
import java.time.Instant;
import java.util.Collection;
import java.util.Comparator;
import java.util.List;
import java.util.Locale;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.locks.ReentrantLock;
import java.util.stream.Collectors;

/**
 * Thread-safe in-memory fallback implementation of {@link NotificationOutboxRepository}.
 * Uses {@link ConcurrentHashMap} and {@link ReentrantLock} without {@code synchronized} for virtual-thread safety.
 */
public class InMemoryNotificationOutboxRepository implements NotificationOutboxRepository {

    private final ConcurrentHashMap<String, NotificationOutboxRecord> store = new ConcurrentHashMap<>();
    private final ReentrantLock writeLock = new ReentrantLock();

    @Override
    public void enqueue(NotificationOutboxRecord record) {
        validateRecord(record);
        writeLock.lock();
        try {
            if (store.containsKey(record.id())) {
                throw new WakerException(ErrorCode.CONFLICT, "Outbox record already exists: " + record.id());
            }
            store.put(record.id(), normalize(record));
        } finally {
            writeLock.unlock();
        }
    }

    @Override
    public boolean enqueueIfAbsent(NotificationOutboxRecord record) {
        validateRecord(record);
        String payload = normalizePayload(record.payloadJson());
        writeLock.lock();
        try {
            if (store.containsKey(record.id())) {
                return false;
            }
            if (record.taskId() != null
                    && existsMatchingTaskPayloadLocked(record.taskId(), record.channelType(), payload)) {
                return false;
            }
            store.put(record.id(), normalize(record));
            return true;
        } finally {
            writeLock.unlock();
        }
    }

    @Override
    public Optional<NotificationOutboxRecord> findById(String id) {
        if (id == null) {
            return Optional.empty();
        }
        return Optional.ofNullable(store.get(id));
    }

    @Override
    public boolean existsByTaskAndChannelAndPayload(String taskId, String channelType, String payloadJson) {
        if (taskId == null || channelType == null) {
            return false;
        }
        String payload = normalizePayload(payloadJson);
        return existsMatchingTaskPayloadLocked(taskId, channelType, payload);
    }

    @Override
    public List<NotificationOutboxRecord> listPending(int limit) {
        int safeLimit = Math.max(1, Math.min(limit, 200));
        return store.values().stream()
                .filter(r -> "pending".equals(r.status()))
                .sorted(Comparator.comparing(
                        NotificationOutboxRecord::createdAt, Comparator.nullsLast(Comparator.naturalOrder())))
                .limit(safeLimit)
                .toList();
    }

    @Override
    public List<NotificationOutboxRecord> listDispatchable(
            int limit, Collection<String> allowedChannels, int maxRetries, Instant retryFailedBefore) {
        int safeLimit = Math.max(1, Math.min(limit, 200));
        int effectiveMaxRetries = Math.max(0, maxRetries);
        Instant cutoff = retryFailedBefore != null ? retryFailedBefore : Instant.now();

        Set<String> channelSet = allowedChannels == null
                ? null
                : allowedChannels.stream()
                        .filter(c -> c != null && !c.isBlank())
                        .map(c -> c.trim().toLowerCase(Locale.ROOT))
                        .collect(Collectors.toSet());
        if (channelSet != null && channelSet.isEmpty()) {
            return List.of();
        }

        return store.values().stream()
                .filter(r -> {
                    if (channelSet != null) {
                        String ch = r.channelType() == null
                                ? ""
                                : r.channelType().trim().toLowerCase(Locale.ROOT);
                        if (!channelSet.contains(ch)) {
                            return false;
                        }
                    }
                    if ("pending".equals(r.status())) {
                        return true;
                    }
                    if ("failed".equals(r.status())) {
                        int retryCap = Math.min(Math.max(1, r.maxRetries()), effectiveMaxRetries);
                        if (r.retryCount() < retryCap) {
                            Instant updated = r.updatedAt() != null ? r.updatedAt() : r.createdAt();
                            return updated == null || !updated.isAfter(cutoff);
                        }
                    }
                    return false;
                })
                .sorted(Comparator.comparingInt(NotificationOutboxRecord::retryCount)
                        .thenComparing(
                                NotificationOutboxRecord::updatedAt, Comparator.nullsLast(Comparator.naturalOrder()))
                        .thenComparing(
                                NotificationOutboxRecord::createdAt, Comparator.nullsLast(Comparator.naturalOrder())))
                .limit(safeLimit)
                .toList();
    }

    @Override
    public List<NotificationOutboxRecord> listByTask(String taskId) {
        if (taskId == null) {
            return List.of();
        }
        return store.values().stream()
                .filter(r -> Objects.equals(taskId, r.taskId()))
                .sorted(Comparator.comparing(
                                NotificationOutboxRecord::createdAt, Comparator.nullsLast(Comparator.naturalOrder()))
                        .reversed())
                .toList();
    }

    @Override
    public List<NotificationOutboxRecord> listByUser(String userId, int limit) {
        return listByUser(userId, null, limit);
    }

    @Override
    public List<NotificationOutboxRecord> listByUser(String userId, String status, int limit) {
        if (userId == null) {
            return List.of();
        }
        int safeLimit = Math.max(1, Math.min(limit, 200));
        String cleanStatus = (status == null || status.isBlank()) ? null : status.trim();
        return store.values().stream()
                .filter(r -> Objects.equals(userId, r.userId())
                        && (cleanStatus == null || cleanStatus.equalsIgnoreCase(r.status())))
                .sorted(Comparator.comparing(
                                NotificationOutboxRecord::createdAt, Comparator.nullsLast(Comparator.naturalOrder()))
                        .reversed())
                .limit(safeLimit)
                .toList();
    }

    @Override
    public int markSent(String id) {
        return markSent(id, null, Instant.now());
    }

    @Override
    public int markSent(String id, String deliveryReceipt, Instant deliveredAt) {
        if (id == null) {
            return 0;
        }
        writeLock.lock();
        try {
            NotificationOutboxRecord existing = store.get(id);
            if (existing == null) {
                return 0;
            }
            Instant now = Instant.now();
            Instant effectiveDeliveredAt = deliveredAt != null ? deliveredAt : now;
            store.put(
                    id,
                    new NotificationOutboxRecord(
                            existing.id(),
                            existing.userId(),
                            existing.taskId(),
                            existing.channelType(),
                            existing.payloadJson(),
                            "sent",
                            existing.retryCount(),
                            null,
                            existing.createdAt(),
                            now,
                            existing.maxRetries(),
                            truncateReceipt(deliveryReceipt),
                            effectiveDeliveredAt));
            return 1;
        } finally {
            writeLock.unlock();
        }
    }

    @Override
    public int markFailed(String id, String errorMessage) {
        if (id == null) {
            return 0;
        }
        writeLock.lock();
        try {
            NotificationOutboxRecord existing = store.get(id);
            if (existing == null) {
                return 0;
            }
            int nextRetryCount = existing.retryCount() + 1;
            int effectiveMaxRetries = Math.max(1, existing.maxRetries());
            String nextStatus = nextRetryCount >= effectiveMaxRetries ? "dead_letter" : "failed";
            store.put(
                    id,
                    new NotificationOutboxRecord(
                            existing.id(),
                            existing.userId(),
                            existing.taskId(),
                            existing.channelType(),
                            existing.payloadJson(),
                            nextStatus,
                            nextRetryCount,
                            errorMessage,
                            existing.createdAt(),
                            Instant.now(),
                            existing.maxRetries(),
                            existing.deliveryReceipt(),
                            existing.deliveredAt()));
            return 1;
        } finally {
            writeLock.unlock();
        }
    }

    @Override
    public int markDeadLetter(String id, String errorMessage) {
        if (id == null) {
            return 0;
        }
        writeLock.lock();
        try {
            NotificationOutboxRecord existing = store.get(id);
            if (existing == null) {
                return 0;
            }
            store.put(
                    id,
                    new NotificationOutboxRecord(
                            existing.id(),
                            existing.userId(),
                            existing.taskId(),
                            existing.channelType(),
                            existing.payloadJson(),
                            "dead_letter",
                            existing.retryCount(),
                            errorMessage,
                            existing.createdAt(),
                            Instant.now(),
                            existing.maxRetries(),
                            existing.deliveryReceipt(),
                            existing.deliveredAt()));
            return 1;
        } finally {
            writeLock.unlock();
        }
    }

    @Override
    public int resetForRetry(String id, String channelType, String payloadJson) {
        if (id == null) {
            return 0;
        }
        writeLock.lock();
        try {
            NotificationOutboxRecord existing = store.get(id);
            if (existing == null) {
                return 0;
            }
            String nextChannel =
                    (channelType == null || channelType.isBlank()) ? existing.channelType() : channelType.trim();
            String nextPayload = (payloadJson == null || payloadJson.isBlank()) ? "{}" : payloadJson;
            store.put(
                    id,
                    new NotificationOutboxRecord(
                            existing.id(),
                            existing.userId(),
                            existing.taskId(),
                            nextChannel,
                            nextPayload,
                            "pending",
                            0,
                            null,
                            existing.createdAt(),
                            Instant.now(),
                            existing.maxRetries(),
                            null,
                            null));
            return 1;
        } finally {
            writeLock.unlock();
        }
    }

    private boolean existsMatchingTaskPayloadLocked(String taskId, String channelType, String payload) {
        return store.values().stream()
                .anyMatch(r -> Objects.equals(taskId, r.taskId())
                        && Objects.equals(channelType, r.channelType())
                        && Objects.equals(payload, r.payloadJson()));
    }

    private static void validateRecord(NotificationOutboxRecord record) {
        Objects.requireNonNull(record, "record must not be null");
        Objects.requireNonNull(record.id(), "record.id must not be null");
        Objects.requireNonNull(record.userId(), "record.userId must not be null");
        Objects.requireNonNull(record.channelType(), "record.channelType must not be null");
    }

    private static NotificationOutboxRecord normalize(NotificationOutboxRecord record) {
        Instant now = record.createdAt() != null ? record.createdAt() : Instant.now();
        Instant updated = record.updatedAt() != null ? record.updatedAt() : now;
        int effectiveMaxRetries =
                record.maxRetries() <= 0 ? NotificationOutboxRecord.DEFAULT_MAX_RETRIES : record.maxRetries();
        return new NotificationOutboxRecord(
                record.id(),
                record.userId(),
                record.taskId(),
                record.channelType(),
                normalizePayload(record.payloadJson()),
                (record.status() == null || record.status().isBlank()) ? "pending" : record.status(),
                Math.max(0, record.retryCount()),
                record.lastError(),
                now,
                updated,
                effectiveMaxRetries,
                truncateReceipt(record.deliveryReceipt()),
                record.deliveredAt());
    }

    private static String normalizePayload(String payloadJson) {
        return payloadJson == null ? "{}" : payloadJson;
    }

    private static String truncateReceipt(String deliveryReceipt) {
        if (deliveryReceipt == null) {
            return null;
        }
        return deliveryReceipt.length() > 255 ? deliveryReceipt.substring(0, 255) : deliveryReceipt;
    }
}
