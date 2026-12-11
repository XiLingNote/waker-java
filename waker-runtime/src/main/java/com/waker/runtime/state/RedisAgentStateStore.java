package com.waker.runtime.state;

import com.fasterxml.jackson.core.type.TypeReference;
import io.agentscope.core.state.AgentStateStore;
import io.agentscope.core.state.ConcurrentSessionModificationException;
import io.agentscope.core.state.State;
import io.agentscope.core.state.VersionedState;
import io.agentscope.core.util.JsonCodec;
import io.agentscope.core.util.JsonUtils;
import java.util.ArrayList;
import java.util.List;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;

/**
 * Distributed Redis-backed {@link AgentStateStore} enabling cross-restart session continuity and optimistic locking
 * for AgentScope {@code HarnessAgent} / {@code ReActAgent}.
 *
 * <p>Uses AgentScope's official {@link JsonUtils#getJsonCodec()} so complex polymorphic state objects
 * (such as {@code AgentState} and {@code Msg}) round-trip losslessly.
 */
public final class RedisAgentStateStore implements AgentStateStore {

    public static final String ANONYMOUS_USER = "_anon";
    public static final long DEFAULT_TTL_SECONDS = 604_800L;

    private static final TypeReference<List<String>> STRING_LIST_TYPE = new TypeReference<>() {};

    private final RedisStateClient client;
    private final long ttlSeconds;

    public RedisAgentStateStore(RedisStateClient client) {
        this(client, DEFAULT_TTL_SECONDS);
    }

    public RedisAgentStateStore(RedisStateClient client, long ttlSeconds) {
        this.client = Objects.requireNonNull(client, "client must not be null");
        this.ttlSeconds = Math.max(0L, ttlSeconds);
    }

    public long ttlSeconds() {
        return ttlSeconds;
    }

    @Override
    public boolean supportsVersioning() {
        return true;
    }

    @Override
    public void save(String userId, String sessionId, String key, State value) {
        String normalizedUser = normalizeUser(userId);
        String validSession = requireNonBlank(sessionId, "sessionId");
        String validKey = requireNonBlank(key, "key");
        Objects.requireNonNull(value, "value must not be null");

        String serialized = codec().toJson(value);
        client.saveSingle(normalizedUser, validSession, validKey, serialized, ttlSeconds);
    }

    @Override
    public <T extends State> VersionedState<T> getVersioned(
            String userId, String sessionId, String key, Class<T> type) {
        String normalizedUser = normalizeUser(userId);
        String validSession = requireNonBlank(sessionId, "sessionId");
        String validKey = requireNonBlank(key, "key");
        Objects.requireNonNull(type, "type must not be null");

        RedisStateClient.VersionedJson entry = client.getSingle(normalizedUser, validSession, validKey);
        if (!entry.isPresent()) {
            return new VersionedState<>(null, 0L);
        }
        T decoded = codec().fromJson(entry.json(), type);
        return new VersionedState<>(decoded, entry.version());
    }

    @Override
    public long saveIfVersion(String userId, String sessionId, String key, State value, long expectedVersion) {
        String normalizedUser = normalizeUser(userId);
        String validSession = requireNonBlank(sessionId, "sessionId");
        String validKey = requireNonBlank(key, "key");
        Objects.requireNonNull(value, "value must not be null");
        if (expectedVersion < AgentStateStore.UNVERSIONED) {
            throw new IllegalArgumentException("expectedVersion must be >= -1 (UNVERSIONED), got: " + expectedVersion);
        }

        String serialized = codec().toJson(value);
        long newVersion = client.saveSingleIfVersion(
                normalizedUser, validSession, validKey, serialized, expectedVersion, ttlSeconds);
        if (newVersion < 0L) {
            throw new ConcurrentSessionModificationException(normalizedUser, validSession, validKey, expectedVersion);
        }
        return newVersion;
    }

    @Override
    public void save(String userId, String sessionId, String key, List<? extends State> values) {
        String normalizedUser = normalizeUser(userId);
        String validSession = requireNonBlank(sessionId, "sessionId");
        String validKey = requireNonBlank(key, "key");
        Objects.requireNonNull(values, "values must not be null");

        JsonCodec jsonCodec = codec();
        List<String> encodedItems = new ArrayList<>(values.size());
        for (State item : values) {
            Objects.requireNonNull(item, "list state element must not be null");
            encodedItems.add(jsonCodec.toJson(item));
        }
        String payload = com.waker.common.json.JsonUtils.toJson(encodedItems);
        client.saveList(normalizedUser, validSession, validKey, payload, ttlSeconds);
    }

    @Override
    public <T extends State> Optional<T> get(String userId, String sessionId, String key, Class<T> type) {
        VersionedState<T> versioned = getVersioned(userId, sessionId, key, type);
        return Optional.ofNullable(versioned.value());
    }

    @Override
    public <T extends State> List<T> getList(String userId, String sessionId, String key, Class<T> itemType) {
        String normalizedUser = normalizeUser(userId);
        String validSession = requireNonBlank(sessionId, "sessionId");
        String validKey = requireNonBlank(key, "key");
        Objects.requireNonNull(itemType, "itemType must not be null");

        Optional<String> rawPayload = client.getList(normalizedUser, validSession, validKey);
        if (rawPayload.isEmpty()) {
            return List.of();
        }
        List<String> encodedItems = com.waker.common.json.JsonUtils.fromJson(rawPayload.get(), STRING_LIST_TYPE);
        if (encodedItems == null || encodedItems.isEmpty()) {
            return List.of();
        }
        JsonCodec jsonCodec = codec();
        List<T> decoded = new ArrayList<>(encodedItems.size());
        for (String itemJson : encodedItems) {
            decoded.add(jsonCodec.fromJson(itemJson, itemType));
        }
        return decoded;
    }

    @Override
    public boolean exists(String userId, String sessionId) {
        String normalizedUser = normalizeUser(userId);
        String validSession = requireNonBlank(sessionId, "sessionId");
        return client.sessionExists(normalizedUser, validSession);
    }

    @Override
    public void delete(String userId, String sessionId) {
        String normalizedUser = normalizeUser(userId);
        String validSession = requireNonBlank(sessionId, "sessionId");
        client.deleteSession(normalizedUser, validSession);
    }

    @Override
    public void delete(String userId, String sessionId, String key) {
        String normalizedUser = normalizeUser(userId);
        String validSession = requireNonBlank(sessionId, "sessionId");
        String validKey = requireNonBlank(key, "key");
        client.deleteKey(normalizedUser, validSession, validKey);
    }

    @Override
    public Set<String> listSessionIds(String userId) {
        return client.listSessionIds(normalizeUser(userId));
    }

    static String normalizeUser(String userId) {
        return (userId == null || userId.isBlank()) ? ANONYMOUS_USER : userId.trim();
    }

    private static String requireNonBlank(String value, String fieldName) {
        Objects.requireNonNull(value, fieldName + " must not be null");
        String trimmed = value.trim();
        if (trimmed.isEmpty()) {
            throw new IllegalArgumentException(fieldName + " must not be blank");
        }
        return trimmed;
    }

    private static JsonCodec codec() {
        return JsonUtils.getJsonCodec();
    }
}
