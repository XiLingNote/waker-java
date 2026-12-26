package com.waker.server.auth;

import com.waker.common.error.ErrorCode;
import com.waker.common.error.WakerException;
import java.time.Instant;
import java.util.List;
import java.util.Locale;
import java.util.Objects;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.locks.ReentrantLock;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.core.env.Environment;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.data.redis.core.script.DefaultRedisScript;
import org.springframework.stereotype.Component;

/**
 * Brute-force login throttle keyed by username + client IP.
 *
 * <p>Supports two storage modes without {@code synchronized} (safe for JDK 21 virtual threads):
 * <ul>
 *   <li><b>Cluster Redis mode</b> (automatically enabled when {@code waker.runtime.state-store.type=redis}
 *       or {@code waker.cluster.coordination-mode=redis}): shares attempt counters atomically across
 *       server replicas via Lua {@code INCR + EXPIRE}.</li>
 *   <li><b>Local in-memory mode</b> (default for single-node / offline environments and automatic fallback
 *       on transient Redis errors): uses {@link ConcurrentHashMap} + {@link ReentrantLock}.</li>
 * </ul>
 */
@Component
public final class LoginThrottle {

    private static final Logger log = LoggerFactory.getLogger(LoginThrottle.class);
    private static final String DEFAULT_REDIS_PREFIX = "waker:auth:login-throttle:";

    private static final DefaultRedisScript<Long> INCR_WITH_WINDOW_SCRIPT = new DefaultRedisScript<>(
            """
            local count = redis.call('INCR', KEYS[1])
            if count == 1 then
                redis.call('EXPIRE', KEYS[1], tonumber(ARGV[1]))
            end
            return count
            """,
            Long.class);

    private final AuthProperties properties;
    private final StringRedisTemplate redisTemplate;
    private final String redisKeyPrefix;
    private final ConcurrentHashMap<String, AttemptWindow> windows = new ConcurrentHashMap<>();
    private final ReentrantLock lock = new ReentrantLock();

    public LoginThrottle(AuthProperties properties) {
        this(properties, null, DEFAULT_REDIS_PREFIX);
    }

    @Autowired
    public LoginThrottle(
            AuthProperties properties,
            Environment environment,
            ObjectProvider<StringRedisTemplate> redisTemplateProvider) {
        this(
                properties,
                resolveRedisTemplate(environment, redisTemplateProvider),
                environment != null
                        ? environment.getProperty("waker.auth.throttle-key-prefix", DEFAULT_REDIS_PREFIX)
                        : DEFAULT_REDIS_PREFIX);
    }

    LoginThrottle(AuthProperties properties, StringRedisTemplate redisTemplate, String redisKeyPrefix) {
        this.properties = Objects.requireNonNull(properties, "properties must not be null");
        this.redisTemplate = redisTemplate;
        this.redisKeyPrefix =
                (redisKeyPrefix == null || redisKeyPrefix.isBlank()) ? DEFAULT_REDIS_PREFIX : redisKeyPrefix.trim();
    }

    private static StringRedisTemplate resolveRedisTemplate(
            Environment environment, ObjectProvider<StringRedisTemplate> provider) {
        if (environment == null || provider == null) {
            return null;
        }
        String explicitMode = environment
                .getProperty("waker.cluster.coordination-mode", "")
                .trim()
                .toLowerCase(Locale.ROOT);
        String stateType = environment
                .getProperty("waker.runtime.state-store.type", "memory")
                .trim()
                .toLowerCase(Locale.ROOT);
        boolean useRedis = "redis".equals(explicitMode) || (explicitMode.isEmpty() && "redis".equals(stateType));
        return useRedis ? provider.getIfAvailable() : null;
    }

    public void checkAllowed(String key) {
        if (redisTemplate != null) {
            try {
                String raw = redisTemplate.opsForValue().get(redisKey(key));
                if (raw != null) {
                    long attempts = Long.parseLong(raw.trim());
                    if (attempts >= properties.maxFailedAttempts()) {
                        throw new WakerException(
                                ErrorCode.RATE_LIMITED, "Too many failed login attempts; please try again later");
                    }
                }
                return;
            } catch (WakerException ex) {
                throw ex;
            } catch (RuntimeException ex) {
                log.warn("Redis login throttle read failed for key={}; falling back to local window", key, ex);
            }
        }
        checkAllowedLocal(key);
    }

    public void recordFailure(String key) {
        if (redisTemplate != null) {
            try {
                long ttlSeconds = Math.max(1L, properties.lockWindowSeconds());
                redisTemplate.execute(INCR_WITH_WINDOW_SCRIPT, List.of(redisKey(key)), Long.toString(ttlSeconds));
                return;
            } catch (RuntimeException ex) {
                log.warn("Redis login throttle increment failed for key={}; recording locally", key, ex);
            }
        }
        recordFailureLocal(key);
    }

    public void recordSuccess(String key) {
        windows.remove(key);
        if (redisTemplate != null) {
            try {
                redisTemplate.delete(redisKey(key));
            } catch (RuntimeException ex) {
                log.warn("Redis login throttle clear failed for key={}", key, ex);
            }
        }
    }

    private void checkAllowedLocal(String key) {
        Instant now = Instant.now();
        AttemptWindow window = windows.get(key);
        if (window == null) {
            return;
        }
        if (window.windowEnd().isBefore(now)) {
            windows.remove(key, window);
            return;
        }
        if (window.attempts() >= properties.maxFailedAttempts()) {
            throw new WakerException(ErrorCode.RATE_LIMITED, "Too many failed login attempts; please try again later");
        }
    }

    private void recordFailureLocal(String key) {
        Instant now = Instant.now();
        lock.lock();
        try {
            windows.compute(key, (k, existing) -> {
                if (existing == null || existing.windowEnd().isBefore(now)) {
                    return new AttemptWindow(1, now.plusSeconds(properties.lockWindowSeconds()));
                }
                return new AttemptWindow(existing.attempts() + 1, existing.windowEnd());
            });
        } finally {
            lock.unlock();
        }
    }

    private String redisKey(String key) {
        return redisKeyPrefix + key;
    }

    private record AttemptWindow(int attempts, Instant windowEnd) {}
}
