package com.waker.storage.user;

import com.waker.common.error.ErrorCode;
import com.waker.common.error.WakerException;
import java.time.Instant;
import java.util.Comparator;
import java.util.List;
import java.util.Objects;
import java.util.Optional;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.locks.ReentrantLock;

/**
 * Thread-safe default in-memory implementation of {@link PatRepository}.
 * Uses {@link ConcurrentHashMap} and {@link ReentrantLock} without {@code synchronized} for JDK 21 virtual threads.
 */
public class InMemoryPatRepository implements PatRepository {

    private final ConcurrentHashMap<String, PatRecord> patsById = new ConcurrentHashMap<>();
    private final ConcurrentHashMap<String, String> patIdByDigest = new ConcurrentHashMap<>();
    private final ReentrantLock writeLock = new ReentrantLock();

    @Override
    public void create(PatRecord pat) {
        Objects.requireNonNull(pat, "pat must not be null");
        Objects.requireNonNull(pat.id(), "pat.id must not be null");
        Objects.requireNonNull(pat.tokenDigest(), "pat.tokenDigest must not be null");

        writeLock.lock();
        try {
            if (patsById.containsKey(pat.id())) {
                throw new WakerException(ErrorCode.CONFLICT, "PAT id already exists: " + pat.id());
            }
            if (patIdByDigest.containsKey(pat.tokenDigest())) {
                throw new WakerException(ErrorCode.CONFLICT, "PAT digest already exists");
            }
            Instant now = pat.createdAt() != null ? pat.createdAt() : Instant.now();
            Instant updated = pat.updatedAt() != null ? pat.updatedAt() : now;
            PatRecord normalized = new PatRecord(
                    pat.id(),
                    pat.userId(),
                    pat.name(),
                    pat.tokenPrefix(),
                    pat.tokenDigest(),
                    pat.scopesJson() == null ? "[]" : pat.scopesJson(),
                    pat.lastUsedAt(),
                    pat.expiresAt(),
                    pat.revokedAt(),
                    now,
                    updated);
            patsById.put(normalized.id(), normalized);
            patIdByDigest.put(normalized.tokenDigest(), normalized.id());
        } finally {
            writeLock.unlock();
        }
    }

    @Override
    public Optional<PatRecord> findByDigest(String tokenDigest) {
        if (tokenDigest == null) {
            return Optional.empty();
        }
        String patId = patIdByDigest.get(tokenDigest);
        if (patId == null) {
            return Optional.empty();
        }
        return Optional.ofNullable(patsById.get(patId));
    }

    @Override
    public List<PatRecord> listByUser(String userId) {
        if (userId == null) {
            return List.of();
        }
        return patsById.values().stream()
                .filter(pat -> userId.equals(pat.userId()))
                .sorted(Comparator.comparing(PatRecord::createdAt, Comparator.nullsLast(Comparator.naturalOrder()))
                        .reversed())
                .toList();
    }

    @Override
    public int touchLastUsed(String patId) {
        if (patId == null) {
            return 0;
        }
        writeLock.lock();
        try {
            PatRecord existing = patsById.get(patId);
            if (existing == null) {
                return 0;
            }
            Instant now = Instant.now();
            PatRecord updated = new PatRecord(
                    existing.id(),
                    existing.userId(),
                    existing.name(),
                    existing.tokenPrefix(),
                    existing.tokenDigest(),
                    existing.scopesJson(),
                    now,
                    existing.expiresAt(),
                    existing.revokedAt(),
                    existing.createdAt(),
                    now);
            patsById.put(patId, updated);
            return 1;
        } finally {
            writeLock.unlock();
        }
    }

    @Override
    public int revoke(String patId, String userId) {
        if (patId == null || userId == null) {
            return 0;
        }
        writeLock.lock();
        try {
            PatRecord existing = patsById.get(patId);
            if (existing == null || !userId.equals(existing.userId()) || existing.revokedAt() != null) {
                return 0;
            }
            Instant now = Instant.now();
            PatRecord updated = new PatRecord(
                    existing.id(),
                    existing.userId(),
                    existing.name(),
                    existing.tokenPrefix(),
                    existing.tokenDigest(),
                    existing.scopesJson(),
                    existing.lastUsedAt(),
                    existing.expiresAt(),
                    now,
                    existing.createdAt(),
                    now);
            patsById.put(patId, updated);
            return 1;
        } finally {
            writeLock.unlock();
        }
    }
}
