package com.waker.storage.channel;

import java.time.Instant;
import java.util.Comparator;
import java.util.List;
import java.util.Objects;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.locks.ReentrantLock;

/**
 * Thread-safe in-memory fallback implementation of {@link ChannelThreadBindingRepository}.
 * Uses {@link ConcurrentHashMap} and {@link ReentrantLock} without {@code synchronized} for virtual-thread safety.
 */
public class InMemoryChannelThreadBindingRepository implements ChannelThreadBindingRepository {

    private final ConcurrentHashMap<BindingKey, ChannelThreadBindingRecord> store = new ConcurrentHashMap<>();
    private final ReentrantLock writeLock = new ReentrantLock();

    @Override
    public ChannelThreadBindingRecord upsert(
            String userId,
            String channelType,
            String externalChatId,
            String externalUserId,
            String threadId,
            String sessionId,
            String employeeId,
            String metadataJson) {
        Objects.requireNonNull(userId, "userId must not be null");
        Objects.requireNonNull(channelType, "channelType must not be null");
        Objects.requireNonNull(externalChatId, "externalChatId must not be null");
        Objects.requireNonNull(externalUserId, "externalUserId must not be null");
        Objects.requireNonNull(threadId, "threadId must not be null");

        String safeSessionId = (sessionId == null || sessionId.isBlank()) ? threadId : sessionId.trim();
        String safeEmployeeId = (employeeId == null || employeeId.isBlank()) ? "general-assistant" : employeeId.trim();
        String safeMeta = metadataJson == null ? "{}" : metadataJson;
        BindingKey key = new BindingKey(channelType, externalChatId, externalUserId);

        writeLock.lock();
        try {
            Instant now = Instant.now();
            ChannelThreadBindingRecord existing = store.get(key);
            ChannelThreadBindingRecord record = existing == null
                    ? new ChannelThreadBindingRecord(
                            UUID.randomUUID().toString(),
                            userId,
                            channelType,
                            externalChatId,
                            externalUserId,
                            threadId,
                            safeSessionId,
                            safeEmployeeId,
                            safeMeta,
                            now,
                            now)
                    : new ChannelThreadBindingRecord(
                            existing.id(),
                            userId,
                            channelType,
                            externalChatId,
                            externalUserId,
                            threadId,
                            safeSessionId,
                            safeEmployeeId,
                            safeMeta,
                            existing.createdAt(),
                            now);
            store.put(key, record);
            return record;
        } finally {
            writeLock.unlock();
        }
    }

    @Override
    public Optional<ChannelThreadBindingRecord> findByChannelAndExternal(
            String channelType, String externalChatId, String externalUserId) {
        if (channelType == null || externalChatId == null || externalUserId == null) {
            return Optional.empty();
        }
        return Optional.ofNullable(store.get(new BindingKey(channelType, externalChatId, externalUserId)));
    }

    @Override
    public Optional<ChannelThreadBindingRecord> findBySessionId(String sessionId) {
        if (sessionId == null || sessionId.isBlank()) {
            return Optional.empty();
        }
        return store.values().stream()
                .filter(r -> Objects.equals(sessionId, r.sessionId()))
                .max(Comparator.comparing(
                        ChannelThreadBindingRecord::updatedAt, Comparator.nullsLast(Comparator.naturalOrder())));
    }

    @Override
    public List<ChannelThreadBindingRecord> listByChannelAndChat(String channelType, String externalChatId) {
        if (channelType == null || externalChatId == null) {
            return List.of();
        }
        return store.values().stream()
                .filter(r -> Objects.equals(channelType, r.channelType())
                        && Objects.equals(externalChatId, r.externalChatId()))
                .sorted(Comparator.comparing(
                                ChannelThreadBindingRecord::updatedAt, Comparator.nullsLast(Comparator.naturalOrder()))
                        .reversed())
                .toList();
    }

    @Override
    public Optional<ChannelThreadBindingRecord> findLatestByChannelAndChat(String channelType, String externalChatId) {
        return listByChannelAndChat(channelType, externalChatId).stream().findFirst();
    }

    @Override
    public Optional<ChannelThreadBindingRecord> findLatestByUserAndChannel(String userId, String channelType) {
        if (userId == null || channelType == null) {
            return Optional.empty();
        }
        return store.values().stream()
                .filter(r -> Objects.equals(userId, r.userId()) && Objects.equals(channelType, r.channelType()))
                .max(Comparator.comparing(
                        ChannelThreadBindingRecord::updatedAt, Comparator.nullsLast(Comparator.naturalOrder())));
    }

    @Override
    public List<ChannelThreadBindingRecord> listByUser(String userId) {
        if (userId == null) {
            return List.of();
        }
        return store.values().stream()
                .filter(r -> Objects.equals(userId, r.userId()))
                .sorted(Comparator.comparing(
                                ChannelThreadBindingRecord::updatedAt, Comparator.nullsLast(Comparator.naturalOrder()))
                        .reversed())
                .toList();
    }

    @Override
    public int deleteByChannelAndUser(String channelType, String externalUserId) {
        if (channelType == null || externalUserId == null) {
            return 0;
        }
        writeLock.lock();
        try {
            int before = store.size();
            store.entrySet()
                    .removeIf(e -> Objects.equals(channelType, e.getKey().channelType())
                            && Objects.equals(externalUserId, e.getKey().externalUserId()));
            return before - store.size();
        } finally {
            writeLock.unlock();
        }
    }

    private record BindingKey(String channelType, String externalChatId, String externalUserId) {}
}
