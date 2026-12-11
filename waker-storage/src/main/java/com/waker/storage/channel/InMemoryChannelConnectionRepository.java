package com.waker.storage.channel;

import java.time.Instant;
import java.util.Comparator;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.locks.ReentrantLock;

/**
 * Thread-safe in-memory fallback implementation of {@link ChannelConnectionRepository}.
 * Uses {@link ConcurrentHashMap} and {@link ReentrantLock} without {@code synchronized} for virtual-thread safety.
 */
public class InMemoryChannelConnectionRepository implements ChannelConnectionRepository {

    private final ConcurrentHashMap<ConnectionKey, ChannelConnectionRecord> store = new ConcurrentHashMap<>();
    private final ReentrantLock writeLock = new ReentrantLock();

    @Override
    public ChannelConnectionRecord upsertConnected(
            String ownerUserId,
            String provider,
            String externalAccountId,
            String externalAccountName,
            String workspaceId,
            String workspaceName,
            String scopesJson,
            String metadataJson) {
        Objects.requireNonNull(ownerUserId, "ownerUserId must not be null");
        Objects.requireNonNull(provider, "provider must not be null");
        Objects.requireNonNull(externalAccountId, "externalAccountId must not be null");

        String safeScopes = scopesJson == null ? "[]" : scopesJson;
        String safeMeta = metadataJson == null ? "{}" : metadataJson;
        ConnectionKey key = new ConnectionKey(provider, externalAccountId);

        writeLock.lock();
        try {
            Instant now = Instant.now();
            ChannelConnectionRecord existing = store.get(key);
            ChannelConnectionRecord record = existing == null
                    ? new ChannelConnectionRecord(
                            UUID.randomUUID().toString(),
                            ownerUserId,
                            provider,
                            "connected",
                            externalAccountId,
                            externalAccountName,
                            workspaceId,
                            workspaceName,
                            safeScopes,
                            safeMeta,
                            now,
                            now)
                    : new ChannelConnectionRecord(
                            existing.id(),
                            ownerUserId,
                            provider,
                            "connected",
                            externalAccountId,
                            externalAccountName,
                            workspaceId,
                            workspaceName,
                            safeScopes,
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
    public Optional<ChannelConnectionRecord> findByProviderAndExternalAccount(
            String provider, String externalAccountId) {
        if (provider == null || externalAccountId == null) {
            return Optional.empty();
        }
        return Optional.ofNullable(store.get(new ConnectionKey(provider, externalAccountId)));
    }

    @Override
    public Optional<ChannelConnectionRecord> findConnectedByProviderAndExternalAccount(
            String provider, String externalAccountId) {
        return findByProviderAndExternalAccount(provider, externalAccountId)
                .filter(rec -> "connected".equals(rec.status()));
    }

    @Override
    public List<ChannelConnectionRecord> listByOwner(String ownerUserId) {
        if (ownerUserId == null) {
            return List.of();
        }
        return store.values().stream()
                .filter(r -> Objects.equals(ownerUserId, r.ownerUserId()))
                .sorted(Comparator.comparing(
                                ChannelConnectionRecord::updatedAt, Comparator.nullsLast(Comparator.naturalOrder()))
                        .reversed())
                .toList();
    }

    @Override
    public List<ChannelConnectionRecord> listConnectedByOwnerAndProvider(String ownerUserId, String provider) {
        if (ownerUserId == null || provider == null) {
            return List.of();
        }
        return store.values().stream()
                .filter(r -> Objects.equals(ownerUserId, r.ownerUserId())
                        && Objects.equals(provider, r.provider())
                        && "connected".equals(r.status()))
                .sorted(Comparator.comparing(
                                ChannelConnectionRecord::updatedAt, Comparator.nullsLast(Comparator.naturalOrder()))
                        .reversed())
                .toList();
    }

    @Override
    public int disconnectByIdAndOwner(String connectionId, String ownerUserId) {
        if (connectionId == null || ownerUserId == null) {
            return 0;
        }
        writeLock.lock();
        try {
            for (Map.Entry<ConnectionKey, ChannelConnectionRecord> entry : store.entrySet()) {
                ChannelConnectionRecord rec = entry.getValue();
                if (Objects.equals(connectionId, rec.id())
                        && Objects.equals(ownerUserId, rec.ownerUserId())
                        && !"revoked".equals(rec.status())) {
                    store.put(
                            entry.getKey(),
                            new ChannelConnectionRecord(
                                    rec.id(),
                                    rec.ownerUserId(),
                                    rec.provider(),
                                    "revoked",
                                    rec.externalAccountId(),
                                    rec.externalAccountName(),
                                    rec.workspaceId(),
                                    rec.workspaceName(),
                                    rec.scopesJson(),
                                    rec.metadataJson(),
                                    rec.createdAt(),
                                    Instant.now()));
                    return 1;
                }
            }
            return 0;
        } finally {
            writeLock.unlock();
        }
    }

    @Override
    public int disconnectAllByProvider(String provider) {
        if (provider == null) {
            return 0;
        }
        writeLock.lock();
        try {
            int count = 0;
            Instant now = Instant.now();
            for (Map.Entry<ConnectionKey, ChannelConnectionRecord> entry : store.entrySet()) {
                ChannelConnectionRecord rec = entry.getValue();
                if (Objects.equals(provider, rec.provider()) && !"revoked".equals(rec.status())) {
                    store.put(
                            entry.getKey(),
                            new ChannelConnectionRecord(
                                    rec.id(),
                                    rec.ownerUserId(),
                                    rec.provider(),
                                    "revoked",
                                    rec.externalAccountId(),
                                    rec.externalAccountName(),
                                    rec.workspaceId(),
                                    rec.workspaceName(),
                                    rec.scopesJson(),
                                    rec.metadataJson(),
                                    rec.createdAt(),
                                    now));
                    count++;
                }
            }
            return count;
        } finally {
            writeLock.unlock();
        }
    }

    private record ConnectionKey(String provider, String externalAccountId) {}
}
