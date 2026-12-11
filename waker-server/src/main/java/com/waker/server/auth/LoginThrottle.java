package com.waker.server.auth;

import com.waker.common.error.ErrorCode;
import com.waker.common.error.WakerException;
import java.time.Instant;
import java.util.Objects;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.locks.ReentrantLock;
import org.springframework.stereotype.Component;

/**
 * In-memory brute-force login throttle keyed by username + client IP.
 * Uses {@link ConcurrentHashMap} and {@link ReentrantLock} without {@code synchronized} for JDK 21 virtual threads.
 */
@Component
public final class LoginThrottle {

    private final AuthProperties properties;
    private final ConcurrentHashMap<String, AttemptWindow> windows = new ConcurrentHashMap<>();
    private final ReentrantLock lock = new ReentrantLock();

    public LoginThrottle(AuthProperties properties) {
        this.properties = Objects.requireNonNull(properties, "properties must not be null");
    }

    public void checkAllowed(String key) {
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

    public void recordFailure(String key) {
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

    public void recordSuccess(String key) {
        windows.remove(key);
    }

    private record AttemptWindow(int attempts, Instant windowEnd) {}
}
