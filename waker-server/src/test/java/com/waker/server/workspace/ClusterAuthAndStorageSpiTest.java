package com.waker.server.workspace;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import com.waker.common.error.ErrorCode;
import com.waker.common.error.WakerException;
import com.waker.server.auth.AuthProperties;
import com.waker.server.auth.LoginThrottle;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.util.List;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicLong;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.data.redis.core.ValueOperations;
import org.springframework.data.redis.core.script.RedisScript;
import org.springframework.mock.env.MockEnvironment;

class ClusterAuthAndStorageSpiTest {

    @TempDir
    Path tempDir;

    @Test
    void localWorkspaceStorageBackendRoundTripsAndBlocksPathTraversal() {
        WorkspaceStorageProperties props = new WorkspaceStorageProperties(
                tempDir.toString(), 10, 1024 * 1024L, 10 * 1024 * 1024L, 8192, 30, true, 3, true, 4000);
        WorkspaceFileStore fileStore = new WorkspaceFileStore(props);
        WorkspaceStorageBackend backend = new LocalWorkspaceStorageBackend(fileStore);

        assertThat(backend.backendType()).isEqualTo("local");

        String objectKey = "users/u-1/project-objects/report.md";
        byte[] payload = "# Quarterly Briefing\nAll green.".getBytes(StandardCharsets.UTF_8);

        assertThat(backend.exists(objectKey)).isFalse();
        backend.putBytes(objectKey, payload);
        assertThat(backend.exists(objectKey)).isTrue();
        assertThat(backend.readBytes(objectKey)).isEqualTo(payload);

        assertThat(backend.deleteIfExists(objectKey)).isTrue();
        assertThat(backend.exists(objectKey)).isFalse();

        assertThatThrownBy(() -> backend.putBytes("../escape.txt", payload))
                .isInstanceOf(WakerException.class)
                .extracting(ex -> ((WakerException) ex).errorCode())
                .isEqualTo(ErrorCode.PATH_TRAVERSAL_DENIED);
    }

    @Test
    @SuppressWarnings("unchecked")
    void loginThrottleSharesAttemptsAcrossReplicasInRedisModeAndClearsOnSuccess() {
        StringRedisTemplate redisTemplate = mock(StringRedisTemplate.class);
        ValueOperations<String, String> valueOps = mock(ValueOperations.class);
        when(redisTemplate.opsForValue()).thenReturn(valueOps);

        ConcurrentHashMap<String, AtomicLong> sharedRedisStore = new ConcurrentHashMap<>();
        when(redisTemplate.execute(any(RedisScript.class), any(List.class), any()))
                .thenAnswer(inv -> {
                    List<String> keys = inv.getArgument(1);
                    return sharedRedisStore
                            .computeIfAbsent(keys.get(0), k -> new AtomicLong())
                            .incrementAndGet();
                });
        when(valueOps.get(any())).thenAnswer(inv -> {
            String k = inv.getArgument(0);
            AtomicLong val = sharedRedisStore.get(k);
            return val == null ? null : Long.toString(val.get());
        });
        when(redisTemplate.delete(any(String.class))).thenAnswer(inv -> {
            String k = inv.getArgument(0);
            return sharedRedisStore.remove(k) != null;
        });

        MockEnvironment env = new MockEnvironment().withProperty("waker.runtime.state-store.type", "redis");
        ObjectProvider<StringRedisTemplate> provider = mock(ObjectProvider.class);
        when(provider.getIfAvailable()).thenReturn(redisTemplate);

        AuthProperties authProps =
                new AuthProperties(true, AuthProperties.DEFAULT_DEV_JWT_SECRET, 3600L, 3, 120L, false, "wkp_", "");

        // Simulate two distinct waker-server replicas sharing the same Redis counter
        LoginThrottle replicaA = new LoginThrottle(authProps, env, provider);
        LoginThrottle replicaB = new LoginThrottle(authProps, env, provider);

        String loginKey = "admin@10.0.0.1";
        replicaA.recordFailure(loginKey);
        replicaB.recordFailure(loginKey);
        replicaA.checkAllowed(loginKey); // 2 < 3 -> still allowed

        replicaB.recordFailure(loginKey); // 3rd failure across replicas -> locked everywhere
        assertThatThrownBy(() -> replicaA.checkAllowed(loginKey))
                .isInstanceOf(WakerException.class)
                .extracting(ex -> ((WakerException) ex).errorCode())
                .isEqualTo(ErrorCode.RATE_LIMITED);

        replicaA.recordSuccess(loginKey);
        verify(redisTemplate).delete(eq("waker:auth:login-throttle:" + loginKey));
        replicaB.checkAllowed(loginKey); // unlocked on both replicas
    }
}
