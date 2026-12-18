package com.waker.storage.dws;

import java.time.Instant;
import java.util.Comparator;
import java.util.List;
import java.util.Objects;
import java.util.Optional;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.locks.ReentrantLock;

/** Thread-safe in-memory {@link DwsAutoReplySettingsRepository} for no-DB profiles and tests. */
public final class InMemoryDwsAutoReplySettingsRepository implements DwsAutoReplySettingsRepository {

    private final ConcurrentHashMap<String, DwsAutoReplySettingsRecord> store = new ConcurrentHashMap<>();
    private final ReentrantLock lock = new ReentrantLock();

    @Override
    public Optional<DwsAutoReplySettingsRecord> findByUser(String userId) {
        return userId == null ? Optional.empty() : Optional.ofNullable(store.get(userId));
    }

    @Override
    public DwsAutoReplySettingsRecord save(DwsAutoReplySettingsRecord s) {
        Objects.requireNonNull(s, "settings must not be null");
        lock.lock();
        try {
            DwsAutoReplySettingsRecord existing = store.get(s.userId());
            Instant now = Instant.now();
            DwsAutoReplySettingsRecord saved = new DwsAutoReplySettingsRecord(
                    s.userId(),
                    s.enabled(),
                    s.mode(),
                    s.scope(),
                    s.employeeId(),
                    s.customInstructions(),
                    s.excludedSenders(),
                    s.maxRepliesPerHour(),
                    s.conversationCooldownSeconds(),
                    s.watchChatIds(),
                    s.forwardToUser(),
                    existing == null ? 1L : existing.version() + 1,
                    existing == null ? now : existing.createdAt(),
                    now);
            store.put(s.userId(), saved);
            return saved;
        } finally {
            lock.unlock();
        }
    }

    @Override
    public List<DwsAutoReplySettingsRecord> listEnabled() {
        return store.values().stream()
                .filter(DwsAutoReplySettingsRecord::enabled)
                .sorted(Comparator.comparing(DwsAutoReplySettingsRecord::userId))
                .toList();
    }
}
