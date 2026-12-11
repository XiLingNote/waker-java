package com.waker.storage.channel;

import java.time.Instant;
import java.util.Comparator;
import java.util.List;
import java.util.Objects;
import java.util.Optional;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.locks.ReentrantLock;

/**
 * Thread-safe in-memory fallback implementation of {@link ChannelRuntimeConfigRepository}
 * supporting optimistic version updates and optional field-level secret encryption.
 * Uses {@link ConcurrentHashMap} and {@link ReentrantLock} without {@code synchronized} for virtual-thread safety.
 */
public class InMemoryChannelRuntimeConfigRepository implements ChannelRuntimeConfigRepository {

    private final ConcurrentHashMap<String, ChannelRuntimeConfigRecord> store = new ConcurrentHashMap<>();
    private final ReentrantLock writeLock = new ReentrantLock();
    private final ChannelSecretCrypto secretCrypto;

    public InMemoryChannelRuntimeConfigRepository() {
        this(ChannelSecretCrypto.noop());
    }

    public InMemoryChannelRuntimeConfigRepository(ChannelSecretCrypto secretCrypto) {
        this.secretCrypto = secretCrypto == null ? ChannelSecretCrypto.noop() : secretCrypto;
    }

    @Override
    public ChannelRuntimeConfigRecord save(String provider, boolean enabled, String configJson) {
        Objects.requireNonNull(provider, "provider must not be null");
        String encryptedJson = secretCrypto.encryptSensitiveJson(configJson == null ? "{}" : configJson);
        writeLock.lock();
        try {
            Instant now = Instant.now();
            ChannelRuntimeConfigRecord existing = store.get(provider);
            ChannelRuntimeConfigRecord stored = existing == null
                    ? new ChannelRuntimeConfigRecord(provider, enabled, encryptedJson, 1L, now, now)
                    : new ChannelRuntimeConfigRecord(
                            provider, enabled, encryptedJson, existing.version() + 1L, existing.createdAt(), now);
            store.put(provider, stored);
            return decryptRecord(stored);
        } finally {
            writeLock.unlock();
        }
    }

    @Override
    public Optional<ChannelRuntimeConfigRecord> saveIfVersion(
            String provider, boolean enabled, String configJson, long expectedVersion) {
        Objects.requireNonNull(provider, "provider must not be null");
        String encryptedJson = secretCrypto.encryptSensitiveJson(configJson == null ? "{}" : configJson);
        writeLock.lock();
        try {
            Instant now = Instant.now();
            ChannelRuntimeConfigRecord existing = store.get(provider);
            if (expectedVersion <= 0) {
                if (existing != null) {
                    return Optional.empty();
                }
                ChannelRuntimeConfigRecord created =
                        new ChannelRuntimeConfigRecord(provider, enabled, encryptedJson, 1L, now, now);
                store.put(provider, created);
                return Optional.of(decryptRecord(created));
            }
            if (existing == null || existing.version() != expectedVersion) {
                return Optional.empty();
            }
            ChannelRuntimeConfigRecord updated = new ChannelRuntimeConfigRecord(
                    provider, enabled, encryptedJson, existing.version() + 1L, existing.createdAt(), now);
            store.put(provider, updated);
            return Optional.of(decryptRecord(updated));
        } finally {
            writeLock.unlock();
        }
    }

    @Override
    public Optional<ChannelRuntimeConfigRecord> findByProvider(String provider) {
        if (provider == null) {
            return Optional.empty();
        }
        return Optional.ofNullable(store.get(provider)).map(this::decryptRecord);
    }

    @Override
    public List<ChannelRuntimeConfigRecord> listAll() {
        return store.values().stream()
                .sorted(Comparator.comparing(ChannelRuntimeConfigRecord::provider))
                .map(this::decryptRecord)
                .toList();
    }

    @Override
    public int deleteByProvider(String provider) {
        if (provider == null) {
            return 0;
        }
        writeLock.lock();
        try {
            return store.remove(provider) != null ? 1 : 0;
        } finally {
            writeLock.unlock();
        }
    }

    /**
     * Exposes raw stored JSON (encrypted if encryption is enabled) for verification in tests.
     */
    public Optional<String> findRawStoredConfigJson(String provider) {
        if (provider == null) {
            return Optional.empty();
        }
        ChannelRuntimeConfigRecord rec = store.get(provider);
        return rec == null ? Optional.empty() : Optional.ofNullable(rec.configJson());
    }

    private ChannelRuntimeConfigRecord decryptRecord(ChannelRuntimeConfigRecord stored) {
        return new ChannelRuntimeConfigRecord(
                stored.provider(),
                stored.enabled(),
                secretCrypto.decryptSensitiveJson(stored.configJson()),
                stored.version(),
                stored.createdAt(),
                stored.updatedAt());
    }
}
