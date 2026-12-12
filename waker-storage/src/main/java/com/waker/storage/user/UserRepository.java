package com.waker.storage.user;

import java.util.List;
import java.util.Optional;

/**
 * Repository contract for user accounts (backed by in-memory store in S03 and PostgreSQL JDBC in S04).
 */
public interface UserRepository {

    long countAll();

    long countActiveAdmins();

    void create(UserRecord user);

    Optional<UserRecord> findById(String id);

    Optional<UserRecord> findByUsername(String username);

    Optional<UserRecord> findByEmail(String email);

    int updatePasswordAndBumpTokenVersion(String userId, String newPasswordHash);

    int bumpTokenVersion(String userId);

    int setActive(String userId, boolean active);

    Optional<String> findPreferencesJson(String userId);

    int updatePreferencesJson(String userId, String preferencesJson);

    List<UserRecord> listAll();
}
