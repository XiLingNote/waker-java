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
 * Thread-safe default in-memory implementation of {@link UserRepository}.
 * Uses {@link ConcurrentHashMap} and {@link ReentrantLock} without {@code synchronized} for JDK 21 virtual threads.
 */
public class InMemoryUserRepository implements UserRepository {

    private final ConcurrentHashMap<String, UserRecord> usersById = new ConcurrentHashMap<>();
    private final ReentrantLock writeLock = new ReentrantLock();

    @Override
    public long countAll() {
        return usersById.size();
    }

    @Override
    public long countActiveAdmins() {
        return usersById.values().stream()
                .filter(u -> u.isAdmin() && u.active())
                .count();
    }

    @Override
    public void create(UserRecord user) {
        Objects.requireNonNull(user, "user must not be null");
        Objects.requireNonNull(user.id(), "user.id must not be null");
        Objects.requireNonNull(user.username(), "user.username must not be null");

        writeLock.lock();
        try {
            if (usersById.containsKey(user.id())) {
                throw new WakerException(ErrorCode.CONFLICT, "User id already exists: " + user.id());
            }
            for (UserRecord existing : usersById.values()) {
                if (user.username().equals(existing.username())) {
                    throw new WakerException(ErrorCode.CONFLICT, "Username already exists: " + user.username());
                }
                if (user.email() != null && user.email().equals(existing.email())) {
                    throw new WakerException(ErrorCode.CONFLICT, "Email already registered: " + user.email());
                }
            }
            Instant now = user.createdAt() != null ? user.createdAt() : Instant.now();
            Instant updated = user.updatedAt() != null ? user.updatedAt() : now;
            UserRecord normalized = new UserRecord(
                    user.id(),
                    user.username(),
                    user.email(),
                    user.passwordHash(),
                    user.role() == null ? "user" : user.role(),
                    user.active(),
                    user.tokenVersion() <= 0 ? 1 : user.tokenVersion(),
                    user.preferencesJson() == null ? "{}" : user.preferencesJson(),
                    now,
                    updated);
            usersById.put(normalized.id(), normalized);
        } finally {
            writeLock.unlock();
        }
    }

    @Override
    public Optional<UserRecord> findById(String id) {
        if (id == null) {
            return Optional.empty();
        }
        return Optional.ofNullable(usersById.get(id));
    }

    @Override
    public Optional<UserRecord> findByUsername(String username) {
        if (username == null) {
            return Optional.empty();
        }
        return usersById.values().stream()
                .filter(u -> username.equals(u.username()))
                .findFirst();
    }

    @Override
    public Optional<UserRecord> findByEmail(String email) {
        if (email == null) {
            return Optional.empty();
        }
        return usersById.values().stream().filter(u -> email.equals(u.email())).findFirst();
    }

    @Override
    public int updatePasswordAndBumpTokenVersion(String userId, String newPasswordHash) {
        if (userId == null) {
            return 0;
        }
        writeLock.lock();
        try {
            UserRecord existing = usersById.get(userId);
            if (existing == null) {
                return 0;
            }
            UserRecord updated = new UserRecord(
                    existing.id(),
                    existing.username(),
                    existing.email(),
                    newPasswordHash,
                    existing.role(),
                    existing.active(),
                    existing.tokenVersion() + 1,
                    existing.preferencesJson(),
                    existing.createdAt(),
                    Instant.now());
            usersById.put(userId, updated);
            return 1;
        } finally {
            writeLock.unlock();
        }
    }

    @Override
    public int bumpTokenVersion(String userId) {
        if (userId == null) {
            return 0;
        }
        writeLock.lock();
        try {
            UserRecord existing = usersById.get(userId);
            if (existing == null) {
                return 0;
            }
            UserRecord updated = new UserRecord(
                    existing.id(),
                    existing.username(),
                    existing.email(),
                    existing.passwordHash(),
                    existing.role(),
                    existing.active(),
                    existing.tokenVersion() + 1,
                    existing.preferencesJson(),
                    existing.createdAt(),
                    Instant.now());
            usersById.put(userId, updated);
            return 1;
        } finally {
            writeLock.unlock();
        }
    }

    @Override
    public int setActive(String userId, boolean active) {
        if (userId == null) {
            return 0;
        }
        writeLock.lock();
        try {
            UserRecord existing = usersById.get(userId);
            if (existing == null) {
                return 0;
            }
            UserRecord updated = new UserRecord(
                    existing.id(),
                    existing.username(),
                    existing.email(),
                    existing.passwordHash(),
                    existing.role(),
                    active,
                    existing.tokenVersion(),
                    existing.preferencesJson(),
                    existing.createdAt(),
                    Instant.now());
            usersById.put(userId, updated);
            return 1;
        } finally {
            writeLock.unlock();
        }
    }

    @Override
    public Optional<String> findPreferencesJson(String userId) {
        if (userId == null) {
            return Optional.empty();
        }
        UserRecord existing = usersById.get(userId);
        if (existing == null) {
            return Optional.empty();
        }
        String json = existing.preferencesJson();
        return Optional.of(json == null || json.isBlank() ? "{}" : json);
    }

    @Override
    public int updatePreferencesJson(String userId, String preferencesJson) {
        if (userId == null) {
            return 0;
        }
        String normalized = (preferencesJson == null || preferencesJson.isBlank()) ? "{}" : preferencesJson;
        writeLock.lock();
        try {
            UserRecord existing = usersById.get(userId);
            if (existing == null) {
                return 0;
            }
            UserRecord updated = new UserRecord(
                    existing.id(),
                    existing.username(),
                    existing.email(),
                    existing.passwordHash(),
                    existing.role(),
                    existing.active(),
                    existing.tokenVersion(),
                    normalized,
                    existing.createdAt(),
                    Instant.now());
            usersById.put(userId, updated);
            return 1;
        } finally {
            writeLock.unlock();
        }
    }

    @Override
    public List<UserRecord> listAll() {
        return usersById.values().stream()
                .sorted(Comparator.comparing(UserRecord::createdAt, Comparator.nullsLast(Comparator.naturalOrder())))
                .toList();
    }
}
