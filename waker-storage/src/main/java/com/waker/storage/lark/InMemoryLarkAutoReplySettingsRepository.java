package com.waker.storage.lark;

import java.time.Instant;
import java.util.Comparator;
import java.util.List;
import java.util.Objects;
import java.util.Optional;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.locks.ReentrantLock;

/** Thread-safe in-memory {@link LarkAutoReplySettingsRepository} for no-DB profiles and tests. */
public final class InMemoryLarkAutoReplySettingsRepository implements LarkAutoReplySettingsRepository {

    private final ConcurrentHashMap<String, LarkAutoReplySettingsRecord> store = new ConcurrentHashMap<>();
    private final ReentrantLock lock = new ReentrantLock();

    @Override
    public Optional<LarkAutoReplySettingsRecord> findByUser(String userId) {
        return userId == null ? Optional.empty() : Optional.ofNullable(store.get(userId));
    }

    @Override
    public LarkAutoReplySettingsRecord save(LarkAutoReplySettingsRecord s) {
        Objects.requireNonNull(s, "settings must not be null");
        lock.lock();
        try {
            LarkAutoReplySettingsRecord existing = store.get(s.userId());
            Instant now = Instant.now();
            LarkAutoReplySettingsRecord saved = new LarkAutoReplySettingsRecord(
                    s.userId(),
                    s.enabled(),
                    s.mode(),
                    s.employeeId(),
                    s.watchChatIds(),
                    s.pollIntervalSeconds(),
                    s.allowedChatIds(),
                    s.allowedSenderIds(),
                    s.excludedSenders(),
                    s.customPrompt(),
                    s.replySuffix(),
                    s.maxDailyReplies(),
                    s.conversationCooldownSeconds(),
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
    public List<LarkAutoReplySettingsRecord> listEnabled() {
        return store.values().stream()
                .filter(LarkAutoReplySettingsRecord::enabled)
                .sorted(Comparator.comparing(LarkAutoReplySettingsRecord::userId))
                .toList();
    }
}
