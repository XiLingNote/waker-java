package com.waker.runtime.state;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.anyList;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import java.util.List;
import java.util.Optional;
import java.util.Set;
import org.junit.jupiter.api.Test;
import org.springframework.data.redis.core.HashOperations;
import org.springframework.data.redis.core.SetOperations;
import org.springframework.data.redis.core.StringRedisTemplate;

class SpringDataRedisStateClientTest {

    @Test
    @SuppressWarnings("unchecked")
    void buildsCollisionFreeKeysAndInvokesLuaScriptsWithExpectedArguments() {
        StringRedisTemplate template = mock(StringRedisTemplate.class);
        HashOperations<String, Object, Object> hashOps = mock(HashOperations.class);
        SetOperations<String, String> setOps = mock(SetOperations.class);
        when(template.opsForHash()).thenReturn(hashOps);
        when(template.opsForSet()).thenReturn(setOps);

        SpringDataRedisStateClient client = new SpringDataRedisStateClient(template, "waker:state:");
        assertEquals("waker:state", client.keyPrefix());

        // Colon encoding prevents segment boundary collisions
        assertEquals(
                "waker:state:session:user%3A1:dingtalk%3Asess-9:single", client.singleKey("user:1", "dingtalk:sess-9"));
        assertEquals(
                "waker:state:session:user%3A1:dingtalk%3Asess-9:versions",
                client.versionsKey("user:1", "dingtalk:sess-9"));
        assertEquals(
                "waker:state:session:user%3A1:dingtalk%3Asess-9:lists", client.listsKey("user:1", "dingtalk:sess-9"));
        assertEquals("waker:state:user:user%3A1:sessions", client.userSessionsKey("user:1"));

        // CAS save invokes SAVE_SINGLE_CAS_SCRIPT with exact keys & args
        List<String> expectedKeys = List.of(
                "waker:state:session:u1:s1:single",
                "waker:state:session:u1:s1:versions",
                "waker:state:session:u1:s1:lists",
                "waker:state:user:u1:sessions");
        when(template.execute(
                        eq(SpringDataRedisStateClient.SAVE_SINGLE_CAS_SCRIPT),
                        eq(expectedKeys),
                        eq("agent_state"),
                        eq("{\"ok\":true}"),
                        eq("2"),
                        eq("7200"),
                        eq("s1")))
                .thenReturn(3L);

        long nextVer = client.saveSingleIfVersion("u1", "s1", "agent_state", "{\"ok\":true}", 2L, 7200L);
        assertEquals(3L, nextVer);

        // Version conflict returns -1L cleanly
        when(template.execute(
                        eq(SpringDataRedisStateClient.SAVE_SINGLE_CAS_SCRIPT),
                        eq(expectedKeys),
                        eq("agent_state"),
                        eq("{\"stale\":true}"),
                        eq("1"),
                        eq("7200"),
                        eq("s1")))
                .thenReturn(-1L);
        assertEquals(-1L, client.saveSingleIfVersion("u1", "s1", "agent_state", "{\"stale\":true}", 1L, 7200L));

        // Atomic versioned read parses [json, version]
        when(template.execute(
                        eq(SpringDataRedisStateClient.GET_SINGLE_VERSIONED_SCRIPT),
                        eq(List.of("waker:state:session:u1:s1:single", "waker:state:session:u1:s1:versions")),
                        eq("agent_state")))
                .thenReturn(List.of("{\"ok\":true}", "3"));
        RedisStateClient.VersionedJson got = client.getSingle("u1", "s1", "agent_state");
        assertTrue(got.isPresent());
        assertEquals("{\"ok\":true}", got.json());
        assertEquals(3L, got.version());

        // Absent read
        when(template.execute(eq(SpringDataRedisStateClient.GET_SINGLE_VERSIONED_SCRIPT), anyList(), eq("missing")))
                .thenReturn(List.of());
        assertFalse(client.getSingle("u1", "s1", "missing").isPresent());

        // List read via hashOps
        when(hashOps.get("waker:state:session:u1:s1:lists", "msgs")).thenReturn("[\"{}\"]");
        assertEquals(Optional.of("[\"{}\"]"), client.getList("u1", "s1", "msgs"));

        // listSessionIds filters out expired sessions and lazily prunes stale index members
        when(setOps.members("waker:state:user:u1:sessions")).thenReturn(Set.of("s-live", "s-expired"));
        when(template.hasKey("waker:state:session:u1:s-live:single")).thenReturn(true);
        when(template.hasKey("waker:state:session:u1:s-expired:single")).thenReturn(false);
        when(template.hasKey("waker:state:session:u1:s-expired:lists")).thenReturn(false);

        Set<String> active = client.listSessionIds("u1");
        assertEquals(Set.of("s-live"), active);
        verify(setOps).remove("waker:state:user:u1:sessions", "s-expired");

        // Delete session and key delegate to atomic Lua scripts
        client.deleteKey("u1", "s1", "agent_state");
        verify(template)
                .execute(
                        eq(SpringDataRedisStateClient.DELETE_KEY_SCRIPT),
                        eq(expectedKeys),
                        eq("agent_state"),
                        eq("s1"));
        client.deleteSession("u1", "s1");
        verify(template).execute(eq(SpringDataRedisStateClient.DELETE_SESSION_SCRIPT), eq(expectedKeys), eq("s1"));
    }
}
