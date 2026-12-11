package com.waker.storage.channel;

import java.time.Instant;
import java.util.Objects;
import java.util.Optional;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.locks.ReentrantLock;

/**
 * Thread-safe in-memory fallback implementation of {@link ChannelConnectCodeRepository}.
 * Uses {@link ConcurrentHashMap} and {@link ReentrantLock} without {@code synchronized} for virtual-thread safety.
 */
public class InMemoryChannelConnectCodeRepository implements ChannelConnectCodeRepository {

    private final ConcurrentHashMap<String, ChannelConnectCodeRecord> store = new ConcurrentHashMap<>();
    private final ReentrantLock lock = new ReentrantLock();

    @Override
    public boolean createWithinCap(
            String ownerUserId,
            String provider,
            String code,
            Instant expiresAt,
            int maxPending,
            Instant now,
            String metadataJson) {
        Objects.requireNonNull(ownerUserId, "ownerUserId must not be null");
        Objects.requireNonNull(provider, "provider must not be null");
        Objects.requireNonNull(code, "code must not be null");
        Objects.requireNonNull(expiresAt, "expiresAt must not be null");
        Instant refNow = now == null ? Instant.now() : now;

        lock.lock();
        try {
            store.entrySet()
                    .removeIf(e -> Objects.equals(ownerUserId, e.getValue().ownerUserId())
                            && Objects.equals(provider, e.getValue().provider())
                            && (!e.getValue().expiresAt().isAfter(refNow)
                                    || e.getValue().consumedAt() != null));

            long activeCount = store.values().stream()
                    .filter(r -> Objects.equals(ownerUserId, r.ownerUserId())
                            && Objects.equals(provider, r.provider())
                            && r.consumedAt() == null
                            && r.expiresAt().isAfter(refNow))
                    .count();
            if (activeCount >= maxPending) {
                return false;
            }
            ChannelConnectCodeRecord record = new ChannelConnectCodeRecord(
                    code,
                    ownerUserId,
                    provider,
                    metadataJson == null ? "{}" : metadataJson,
                    expiresAt,
                    null,
                    refNow,
                    refNow);
            store.put(code, record);
            return true;
        } finally {
            lock.unlock();
        }
    }

    @Override
    public Optional<ChannelConnectCodeRecord> consumeCode(String provider, String code, Instant now) {
        if (provider == null || code == null) {
            return Optional.empty();
        }
        Instant refNow = now == null ? Instant.now() : now;
        lock.lock();
        try {
            ChannelConnectCodeRecord existing = store.get(code);
            if (existing == null
                    || !Objects.equals(provider, existing.provider())
                    || existing.consumedAt() != null
                    || !existing.expiresAt().isAfter(refNow)) {
                return Optional.empty();
            }
            ChannelConnectCodeRecord consumed = new ChannelConnectCodeRecord(
                    existing.code(),
                    existing.ownerUserId(),
                    existing.provider(),
                    existing.metadataJson(),
                    existing.expiresAt(),
                    refNow,
                    existing.createdAt(),
                    refNow);
            store.put(code, consumed);
            return Optional.of(consumed);
        } finally {
            lock.unlock();
        }
    }
}
