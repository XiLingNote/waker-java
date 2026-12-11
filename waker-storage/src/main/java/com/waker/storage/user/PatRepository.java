package com.waker.storage.user;

import java.util.List;
import java.util.Optional;

/**
 * Repository contract for Personal Access Tokens (backed by in-memory store in S03 and PostgreSQL JDBC in S04).
 */
public interface PatRepository {

    void create(PatRecord pat);

    Optional<PatRecord> findByDigest(String tokenDigest);

    List<PatRecord> listByUser(String userId);

    int touchLastUsed(String patId);

    int revoke(String patId, String userId);
}
