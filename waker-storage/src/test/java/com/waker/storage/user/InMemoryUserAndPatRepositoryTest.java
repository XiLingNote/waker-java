package com.waker.storage.user;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.waker.common.error.WakerException;
import java.time.Instant;
import java.util.List;
import org.junit.jupiter.api.Test;

class InMemoryUserAndPatRepositoryTest {

    @Test
    void shouldSupportUserLifecycleAndTokenVersionBumping() {
        InMemoryUserRepository repo = new InMemoryUserRepository();
        assertEquals(0, repo.countAll());

        Instant t1 = Instant.parse("2026-12-11T10:00:00Z");
        UserRecord admin = new UserRecord("u-1", "admin", "admin@example.com", "hash1", "admin", true, 1, "{}", t1, t1);
        repo.create(admin);

        assertEquals(1, repo.countAll());
        assertEquals(1, repo.countActiveAdmins());
        assertTrue(repo.findByUsername("admin").isPresent());
        assertTrue(repo.findByEmail("admin@example.com").isPresent());
        assertThrows(WakerException.class, () -> repo.create(admin));

        assertEquals(1, repo.updatePasswordAndBumpTokenVersion("u-1", "hash2"));
        UserRecord updated = repo.findById("u-1").orElseThrow();
        assertEquals("hash2", updated.passwordHash());
        assertEquals(2, updated.tokenVersion());

        assertEquals(1, repo.bumpTokenVersion("u-1"));
        assertEquals(3, repo.findById("u-1").orElseThrow().tokenVersion());
        assertEquals(0, repo.bumpTokenVersion("missing"));

        assertEquals("{}", repo.findPreferencesJson("u-1").orElseThrow());
        assertEquals(
                1,
                repo.updatePreferencesJson(
                        "u-1", "{\"mode\":\"pro\",\"workspace_mode\":\"research\",\"theme\":\"dark\"}"));
        assertEquals(
                "{\"mode\":\"pro\",\"workspace_mode\":\"research\",\"theme\":\"dark\"}",
                repo.findPreferencesJson("u-1").orElseThrow());
        assertEquals(0, repo.updatePreferencesJson("missing", "{}"));
        assertTrue(repo.findPreferencesJson("missing").isEmpty());

        assertEquals(1, repo.listAll().size());
        assertEquals(1, repo.setActive("u-1", false));
        assertFalse(repo.findById("u-1").orElseThrow().active());
        assertEquals(0, repo.countActiveAdmins());
        assertEquals(1, repo.setActive("u-1", true));
        assertTrue(repo.findById("u-1").orElseThrow().active());
        assertEquals(1, repo.countActiveAdmins());
        assertEquals(0, repo.setActive("missing", false));
    }

    @Test
    void shouldSupportPatCreationLookupTouchAndRevoke() {
        InMemoryPatRepository repo = new InMemoryPatRepository();
        Instant t1 = Instant.parse("2026-12-11T10:00:00Z");
        Instant t2 = Instant.parse("2026-12-11T10:01:00Z");

        PatRecord p1 = new PatRecord(
                "p-1", "u-1", "cli-1", "wkp_abc", "digest-1", "[\"runs:write\"]", null, null, null, t1, t1);
        PatRecord p2 = new PatRecord("p-2", "u-1", "cli-2", "wkp_def", "digest-2", "[]", null, null, null, t2, t2);
        repo.create(p1);
        repo.create(p2);

        List<PatRecord> listed = repo.listByUser("u-1");
        assertEquals(2, listed.size());
        assertEquals("p-2", listed.get(0).id());

        assertTrue(repo.findByDigest("digest-1").isPresent());
        assertEquals(1, repo.touchLastUsed("p-1"));
        assertNotNull(repo.findByDigest("digest-1").orElseThrow().lastUsedAt());

        assertEquals(0, repo.revoke("p-1", "other-user"));
        assertEquals(1, repo.revoke("p-1", "u-1"));
        assertTrue(repo.findByDigest("digest-1").orElseThrow().isRevoked());
        assertEquals(0, repo.revoke("p-1", "u-1"));
        assertFalse(repo.findByDigest("unknown").isPresent());
    }
}
