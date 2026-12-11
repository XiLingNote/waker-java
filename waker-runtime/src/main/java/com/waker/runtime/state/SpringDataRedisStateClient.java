package com.waker.runtime.state;

import io.agentscope.core.state.AgentStateStore;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.data.redis.core.script.DefaultRedisScript;

/**
 * Production {@link RedisStateClient} backed by Spring Data Redis {@link StringRedisTemplate}.
 * Uses Redis Lua scripts for atomic optimistic-locking CAS writes, atomic versioned reads, synchronized TTL renewal,
 * and O(1) session index maintenance without blocking {@code KEYS *} scans or Java {@code synchronized} blocks.
 */
public final class SpringDataRedisStateClient implements RedisStateClient {

    public static final String DEFAULT_KEY_PREFIX = "waker:agent:state";

    static final DefaultRedisScript<Long> SAVE_SINGLE_CAS_SCRIPT = createLongScript(
            """
            local cur = tonumber(redis.call('HGET', KEYS[2], ARGV[1]) or '0')
            local expected = tonumber(ARGV[3])
            if expected >= 0 and cur ~= expected then
                return -1
            end
            local nextVer = cur + 1
            redis.call('HSET', KEYS[1], ARGV[1], ARGV[2])
            redis.call('HSET', KEYS[2], ARGV[1], tostring(nextVer))
            redis.call('SADD', KEYS[4], ARGV[5])
            local ttl = tonumber(ARGV[4])
            if ttl and ttl > 0 then
                redis.call('EXPIRE', KEYS[1], ttl)
                redis.call('EXPIRE', KEYS[2], ttl)
                if redis.call('EXISTS', KEYS[3]) == 1 then
                    redis.call('EXPIRE', KEYS[3], ttl)
                end
                redis.call('EXPIRE', KEYS[4], ttl)
            end
            return nextVer
            """);

    @SuppressWarnings("rawtypes")
    static final DefaultRedisScript<List> GET_SINGLE_VERSIONED_SCRIPT = createListScript(
            """
            local val = redis.call('HGET', KEYS[1], ARGV[1])
            if not val then
                return {}
            end
            local ver = redis.call('HGET', KEYS[2], ARGV[1]) or '1'
            return {val, ver}
            """);

    static final DefaultRedisScript<Long> SAVE_LIST_SCRIPT = createLongScript(
            """
            redis.call('HSET', KEYS[1], ARGV[1], ARGV[2])
            redis.call('SADD', KEYS[4], ARGV[4])
            local ttl = tonumber(ARGV[3])
            if ttl and ttl > 0 then
                redis.call('EXPIRE', KEYS[1], ttl)
                if redis.call('EXISTS', KEYS[2]) == 1 then
                    redis.call('EXPIRE', KEYS[2], ttl)
                end
                if redis.call('EXISTS', KEYS[3]) == 1 then
                    redis.call('EXPIRE', KEYS[3], ttl)
                end
                redis.call('EXPIRE', KEYS[4], ttl)
            end
            return 1
            """);

    static final DefaultRedisScript<Long> DELETE_KEY_SCRIPT = createLongScript(
            """
            redis.call('HDEL', KEYS[1], ARGV[1])
            redis.call('HDEL', KEYS[2], ARGV[1])
            redis.call('HDEL', KEYS[3], ARGV[1])
            if redis.call('HLEN', KEYS[1]) == 0 and redis.call('HLEN', KEYS[3]) == 0 then
                redis.call('DEL', KEYS[1], KEYS[2], KEYS[3])
                redis.call('SREM', KEYS[4], ARGV[2])
            end
            return 1
            """);

    static final DefaultRedisScript<Long> DELETE_SESSION_SCRIPT = createLongScript(
            """
            redis.call('DEL', KEYS[1], KEYS[2], KEYS[3])
            redis.call('SREM', KEYS[4], ARGV[1])
            return 1
            """);

    private final StringRedisTemplate redisTemplate;
    private final String keyPrefix;

    public SpringDataRedisStateClient(StringRedisTemplate redisTemplate, String keyPrefix) {
        this.redisTemplate = Objects.requireNonNull(redisTemplate, "redisTemplate must not be null");
        this.keyPrefix = normalizePrefix(keyPrefix);
    }

    public String keyPrefix() {
        return keyPrefix;
    }

    @Override
    public long saveSingle(String userId, String sessionId, String key, String jsonValue, long ttlSeconds) {
        return saveSingleIfVersion(userId, sessionId, key, jsonValue, AgentStateStore.UNVERSIONED, ttlSeconds);
    }

    @Override
    public long saveSingleIfVersion(
            String userId, String sessionId, String key, String jsonValue, long expectedVersion, long ttlSeconds) {
        List<String> keys = List.of(
                singleKey(userId, sessionId),
                versionsKey(userId, sessionId),
                listsKey(userId, sessionId),
                userSessionsKey(userId));
        Long result = redisTemplate.execute(
                SAVE_SINGLE_CAS_SCRIPT,
                keys,
                key,
                jsonValue,
                Long.toString(expectedVersion),
                Long.toString(Math.max(0L, ttlSeconds)),
                sessionId);
        return result == null ? -1L : result;
    }

    @Override
    public VersionedJson getSingle(String userId, String sessionId, String key) {
        List<String> keys = List.of(singleKey(userId, sessionId), versionsKey(userId, sessionId));
        List<?> raw = redisTemplate.execute(GET_SINGLE_VERSIONED_SCRIPT, keys, key);
        if (raw == null || raw.size() < 2 || raw.get(0) == null) {
            return VersionedJson.absent();
        }
        String json = String.valueOf(raw.get(0));
        long version = Long.parseLong(String.valueOf(raw.get(1)));
        return new VersionedJson(json, version);
    }

    @Override
    public void saveList(String userId, String sessionId, String key, String listPayloadJson, long ttlSeconds) {
        List<String> keys = List.of(
                listsKey(userId, sessionId),
                singleKey(userId, sessionId),
                versionsKey(userId, sessionId),
                userSessionsKey(userId));
        redisTemplate.execute(
                SAVE_LIST_SCRIPT, keys, key, listPayloadJson, Long.toString(Math.max(0L, ttlSeconds)), sessionId);
    }

    @Override
    public Optional<String> getList(String userId, String sessionId, String key) {
        Object raw = redisTemplate.opsForHash().get(listsKey(userId, sessionId), key);
        return raw == null ? Optional.empty() : Optional.of(raw.toString());
    }

    @Override
    public boolean sessionExists(String userId, String sessionId) {
        return Boolean.TRUE.equals(redisTemplate.hasKey(singleKey(userId, sessionId)))
                || Boolean.TRUE.equals(redisTemplate.hasKey(listsKey(userId, sessionId)));
    }

    @Override
    public void deleteSession(String userId, String sessionId) {
        List<String> keys = List.of(
                singleKey(userId, sessionId),
                versionsKey(userId, sessionId),
                listsKey(userId, sessionId),
                userSessionsKey(userId));
        redisTemplate.execute(DELETE_SESSION_SCRIPT, keys, sessionId);
    }

    @Override
    public void deleteKey(String userId, String sessionId, String key) {
        List<String> keys = List.of(
                singleKey(userId, sessionId),
                versionsKey(userId, sessionId),
                listsKey(userId, sessionId),
                userSessionsKey(userId));
        redisTemplate.execute(DELETE_KEY_SCRIPT, keys, key, sessionId);
    }

    @Override
    public Set<String> listSessionIds(String userId) {
        String indexKey = userSessionsKey(userId);
        Set<String> members = redisTemplate.opsForSet().members(indexKey);
        if (members == null || members.isEmpty()) {
            return Set.of();
        }
        LinkedHashSet<String> active = new LinkedHashSet<>();
        for (String sid : members) {
            if (sid == null || sid.isBlank()) {
                continue;
            }
            if (sessionExists(userId, sid)) {
                active.add(sid);
            } else {
                redisTemplate.opsForSet().remove(indexKey, sid);
            }
        }
        return Set.copyOf(active);
    }

    String singleKey(String userId, String sessionId) {
        return keyPrefix + ":session:" + encodeSegment(userId) + ":" + encodeSegment(sessionId) + ":single";
    }

    String versionsKey(String userId, String sessionId) {
        return keyPrefix + ":session:" + encodeSegment(userId) + ":" + encodeSegment(sessionId) + ":versions";
    }

    String listsKey(String userId, String sessionId) {
        return keyPrefix + ":session:" + encodeSegment(userId) + ":" + encodeSegment(sessionId) + ":lists";
    }

    String userSessionsKey(String userId) {
        return keyPrefix + ":user:" + encodeSegment(userId) + ":sessions";
    }

    static String encodeSegment(String raw) {
        return raw.replace("%", "%25")
                .replace(":", "%3A")
                .replace(" ", "%20")
                .replace("\r", "%0D")
                .replace("\n", "%0A");
    }

    private static String normalizePrefix(String keyPrefix) {
        if (keyPrefix == null || keyPrefix.isBlank()) {
            return DEFAULT_KEY_PREFIX;
        }
        String trimmed = keyPrefix.trim();
        while (trimmed.endsWith(":")) {
            trimmed = trimmed.substring(0, trimmed.length() - 1);
        }
        return trimmed.isEmpty() ? DEFAULT_KEY_PREFIX : trimmed;
    }

    private static DefaultRedisScript<Long> createLongScript(String scriptText) {
        DefaultRedisScript<Long> script = new DefaultRedisScript<>();
        script.setScriptText(scriptText);
        script.setResultType(Long.class);
        return script;
    }

    @SuppressWarnings("rawtypes")
    private static DefaultRedisScript<List> createListScript(String scriptText) {
        DefaultRedisScript<List> script = new DefaultRedisScript<>();
        script.setScriptText(scriptText);
        script.setResultType(List.class);
        return script;
    }
}
