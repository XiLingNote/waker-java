package com.waker.runtime.state;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.agentscope.core.message.Msg;
import io.agentscope.core.message.MsgRole;
import io.agentscope.core.state.AgentState;
import io.agentscope.core.state.AgentStateStore;
import io.agentscope.core.state.ConcurrentSessionModificationException;
import io.agentscope.core.state.State;
import io.agentscope.core.state.VersionedState;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.List;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.jupiter.api.Test;

class RedisAgentStateStoreTest {

    public record SampleItemState(String id, String text) implements State {}

    @Test
    void supportsSingleAndListRoundTripsVersioningConflictsAndDeletions() {
        InMemoryRedisStateClient client = new InMemoryRedisStateClient();
        RedisAgentStateStore store = new RedisAgentStateStore(client, 3600L);

        assertTrue(store.supportsVersioning());
        assertEquals(3600L, store.ttlSeconds());

        // Absent versioned read returns version 0 and isPresent == false
        VersionedState<AgentState> absent = store.getVersioned("user-1", "sess-1", "agent_state", AgentState.class);
        assertFalse(absent.isPresent());
        assertEquals(0L, absent.version());
        assertFalse(store.exists("user-1", "sess-1"));

        // Save complex AgentState (containing Msg objects) via saveIfVersion
        AgentState stateV1 = AgentState.builder()
                .sessionId("sess-1")
                .userId("user-1")
                .summary("turn 1 summary")
                .context(List.of(
                        Msg.builder()
                                .name("user")
                                .role(MsgRole.USER)
                                .textContent("hello")
                                .build(),
                        Msg.builder()
                                .name("assistant")
                                .role(MsgRole.ASSISTANT)
                                .textContent("hi there")
                                .build()))
                .curIter(1)
                .build();
        long ver1 = store.saveIfVersion("user-1", "sess-1", "agent_state", stateV1, 0L);
        assertEquals(1L, ver1);
        assertEquals(3600L, client.lastRecordedTtlSeconds());
        assertTrue(store.exists("user-1", "sess-1"));

        // Read back losslessly via both get() and getVersioned()
        Optional<AgentState> loaded = store.get("user-1", "sess-1", "agent_state", AgentState.class);
        assertTrue(loaded.isPresent());
        assertEquals("turn 1 summary", loaded.get().getSummary());
        assertEquals(2, loaded.get().getContext().size());
        assertEquals("hello", loaded.get().getContext().get(0).getTextContent());

        VersionedState<AgentState> versioned1 = store.getVersioned("user-1", "sess-1", "agent_state", AgentState.class);
        assertTrue(versioned1.isPresent());
        assertEquals(1L, versioned1.version());
        assertNotNull(versioned1.value());

        // Optimistic lock success: expectedVersion=1 -> version=2
        AgentState stateV2 = AgentState.builder()
                .sessionId("sess-1")
                .userId("user-1")
                .summary("turn 2 summary")
                .curIter(2)
                .build();
        long ver2 = store.saveIfVersion("user-1", "sess-1", "agent_state", stateV2, 1L);
        assertEquals(2L, ver2);

        // Stale expectedVersion=1 throws ConcurrentSessionModificationException without overwriting v2
        ConcurrentSessionModificationException conflict = assertThrows(
                ConcurrentSessionModificationException.class,
                () -> store.saveIfVersion("user-1", "sess-1", "agent_state", stateV1, 1L));
        assertEquals("user-1", conflict.getUserId());
        assertEquals("sess-1", conflict.getSessionId());
        assertEquals("agent_state", conflict.getKey());
        assertEquals(1L, conflict.getExpectedVersion());
        assertEquals(
                "turn 2 summary",
                store.get("user-1", "sess-1", "agent_state", AgentState.class)
                        .orElseThrow()
                        .getSummary());

        // UNVERSIONED (-1L) overwrites unconditionally and bumps version to 3
        long ver3 = store.saveIfVersion("user-1", "sess-1", "agent_state", stateV1, AgentStateStore.UNVERSIONED);
        assertEquals(3L, ver3);

        // List state save / overwrite / empty list
        store.save("user-1", "sess-1", "items", List.of(new SampleItemState("1", "a"), new SampleItemState("2", "b")));
        List<SampleItemState> loadedItems = store.getList("user-1", "sess-1", "items", SampleItemState.class);
        assertEquals(2, loadedItems.size());
        assertEquals("b", loadedItems.get(1).text());

        // Overwrite with empty list
        store.save("user-1", "sess-1", "items", List.of());
        assertTrue(store.getList("user-1", "sess-1", "items", SampleItemState.class)
                .isEmpty());
        assertTrue(store.getList("user-1", "sess-1", "missing-list", SampleItemState.class)
                .isEmpty());

        // delete(key) removes only target key while session stays alive
        store.delete("user-1", "sess-1", "items");
        assertTrue(store.exists("user-1", "sess-1"));
        store.delete("user-1", "sess-1", "agent_state");
        assertFalse(store.exists("user-1", "sess-1"));
        assertTrue(store.listSessionIds("user-1").isEmpty());
    }

    @Test
    void normalizesAnonymousUsersIsolatesUsersAndHandlesSessionDeleteAndTtlExpiry() {
        AtomicReference<Instant> currentTime = new AtomicReference<>(Instant.parse("2026-12-11T10:00:00Z"));
        Clock mutableClock = new Clock() {
            @Override
            public ZoneOffset getZone() {
                return ZoneOffset.UTC;
            }

            @Override
            public Clock withZone(java.time.ZoneId zone) {
                return this;
            }

            @Override
            public Instant instant() {
                return currentTime.get();
            }
        };

        InMemoryRedisStateClient client = new InMemoryRedisStateClient(mutableClock);
        RedisAgentStateStore store = new RedisAgentStateStore(client, 120L);

        // null and blank userId map identically to "_anon"
        store.save(null, "anon-s1", "k1", new SampleItemState("1", "from-null"));
        assertEquals(
                "from-null",
                store.get("   ", "anon-s1", "k1", SampleItemState.class)
                        .orElseThrow()
                        .text());
        store.save("", "anon-s2", "k1", new SampleItemState("2", "from-empty"));
        assertEquals(Set.of("anon-s1", "anon-s2"), store.listSessionIds(null));

        // Different user stays strictly isolated
        store.save("alice", "anon-s1", "k1", new SampleItemState("3", "from-alice"));
        assertEquals(Set.of("anon-s1"), store.listSessionIds("alice"));

        // Delete entire session
        store.delete(null, "anon-s1");
        assertFalse(store.exists(null, "anon-s1"));
        assertEquals(Set.of("anon-s2"), store.listSessionIds(null));
        assertTrue(store.exists("alice", "anon-s1"));

        // Advance clock past TTL (120s) -> expired sessions disappear cleanly
        currentTime.set(currentTime.get().plusSeconds(121));
        assertFalse(store.exists("alice", "anon-s1"));
        assertTrue(store.listSessionIds("alice").isEmpty());
        assertTrue(store.get("alice", "anon-s1", "k1", SampleItemState.class).isEmpty());
    }
}
