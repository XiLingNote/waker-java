package com.waker.common.trace;

import java.util.Map;
import java.util.Objects;
import java.util.UUID;
import java.util.concurrent.Callable;
import org.slf4j.MDC;

/**
 * Immutable request/run trace context synchronized with SLF4J MDC.
 * Supports explicit context propagation across JDK 21 virtual threads and async SSE streams.
 */
public record TraceContext(String traceId, String threadId, String runId, String userId) {

    public static final String MDC_TRACE_ID = "traceId";
    public static final String MDC_THREAD_ID = "threadId";
    public static final String MDC_RUN_ID = "runId";
    public static final String MDC_USER_ID = "userId";

    public static TraceContext current() {
        return new TraceContext(
                MDC.get(MDC_TRACE_ID), MDC.get(MDC_THREAD_ID), MDC.get(MDC_RUN_ID), MDC.get(MDC_USER_ID));
    }

    public static TraceContext newTrace(String userId) {
        return new TraceContext(generateTraceId(), null, null, userId);
    }

    public static String generateTraceId() {
        return UUID.randomUUID().toString().replace("-", "");
    }

    public TraceContext withTraceId(String nextTraceId) {
        return new TraceContext(nextTraceId, this.threadId, this.runId, this.userId);
    }

    public TraceContext withThreadId(String nextThreadId) {
        return new TraceContext(this.traceId, nextThreadId, this.runId, this.userId);
    }

    public TraceContext withRunId(String nextRunId) {
        return new TraceContext(this.traceId, this.threadId, nextRunId, this.userId);
    }

    public TraceContext withUserId(String nextUserId) {
        return new TraceContext(this.traceId, this.threadId, this.runId, nextUserId);
    }

    public Scope openScope() {
        Map<String, String> previous = MDC.getCopyOfContextMap();
        applyToMdc();
        return new Scope(previous);
    }

    public Runnable wrap(Runnable task) {
        Objects.requireNonNull(task, "task must not be null");
        return () -> {
            try (Scope ignored = openScope()) {
                task.run();
            }
        };
    }

    public <T> Callable<T> wrap(Callable<T> task) {
        Objects.requireNonNull(task, "task must not be null");
        return () -> {
            try (Scope ignored = openScope()) {
                return task.call();
            }
        };
    }

    private void applyToMdc() {
        putOrRemove(MDC_TRACE_ID, traceId);
        putOrRemove(MDC_THREAD_ID, threadId);
        putOrRemove(MDC_RUN_ID, runId);
        putOrRemove(MDC_USER_ID, userId);
    }

    private static void putOrRemove(String key, String value) {
        if (value == null || value.isBlank()) {
            MDC.remove(key);
        } else {
            MDC.put(key, value);
        }
    }

    public static final class Scope implements AutoCloseable {

        private final Map<String, String> previousContext;
        private boolean closed;

        private Scope(Map<String, String> previousContext) {
            this.previousContext = previousContext;
        }

        @Override
        public void close() {
            if (closed) {
                return;
            }
            closed = true;
            if (previousContext == null) {
                MDC.clear();
            } else {
                MDC.setContextMap(previousContext);
            }
        }
    }
}
