package com.waker.sandbox;

import com.waker.common.trace.TraceContext;
import java.util.Objects;
import java.util.function.Supplier;

/**
 * Carries the active human user identity into sandbox tool executions (such as {@code BashTool})
 * so user-scoped CLI profiles (for example {@code DWS_CONFIG_DIR}) remain strictly isolated per user.
 */
public final class SandboxExecutionContext {

    private static final ThreadLocal<String> CURRENT_USER_ID = new ThreadLocal<>();

    private SandboxExecutionContext() {}

    /**
     * Resolves the active userId, preferring the explicit {@link SandboxExecutionContext} scope
     * and falling back to {@link TraceContext#current()}.
     */
    public static String currentUserId() {
        String explicit = CURRENT_USER_ID.get();
        if (explicit != null && !explicit.isBlank()) {
            return explicit.trim();
        }
        String traceUserId = TraceContext.current().userId();
        return (traceUserId != null && !traceUserId.isBlank()) ? traceUserId.trim() : null;
    }

    public static Scope openScope(String userId) {
        String previous = CURRENT_USER_ID.get();
        if (userId == null || userId.isBlank()) {
            CURRENT_USER_ID.remove();
        } else {
            CURRENT_USER_ID.set(userId.trim());
        }
        return new Scope(previous);
    }

    public static <T> T withUser(String userId, Supplier<T> action) {
        Objects.requireNonNull(action, "action must not be null");
        try (Scope ignored = openScope(userId)) {
            return action.get();
        }
    }

    public static final class Scope implements AutoCloseable {

        private final String previous;
        private boolean closed;

        private Scope(String previous) {
            this.previous = previous;
        }

        @Override
        public void close() {
            if (closed) {
                return;
            }
            closed = true;
            if (previous == null) {
                CURRENT_USER_ID.remove();
            } else {
                CURRENT_USER_ID.set(previous);
            }
        }
    }
}
