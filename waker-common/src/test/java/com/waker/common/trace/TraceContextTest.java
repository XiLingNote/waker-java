package com.waker.common.trace;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;

import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.slf4j.MDC;

class TraceContextTest {

    @AfterEach
    void clearMdc() {
        MDC.clear();
    }

    @Test
    void shouldRestorePreviousMdcWhenNestedScopesClose() {
        TraceContext outer = new TraceContext("trace-1", "thread-1", "run-1", "user-1");
        TraceContext inner = outer.withRunId("run-2").withThreadId("thread-2");

        try (TraceContext.Scope ignoredOuter = outer.openScope()) {
            assertEquals("trace-1", TraceContext.current().traceId());
            assertEquals("run-1", TraceContext.current().runId());

            try (TraceContext.Scope ignoredInner = inner.openScope()) {
                assertEquals("trace-1", TraceContext.current().traceId());
                assertEquals("thread-2", TraceContext.current().threadId());
                assertEquals("run-2", TraceContext.current().runId());
            }

            assertEquals("thread-1", TraceContext.current().threadId());
            assertEquals("run-1", TraceContext.current().runId());
        }

        assertNull(TraceContext.current().traceId());
        assertNull(TraceContext.current().userId());
    }

    @Test
    void shouldPropagateMdcToVirtualThreadWhenWrapped() throws Exception {
        TraceContext ctx = TraceContext.newTrace("user-42").withThreadId("t-99").withRunId("r-77");

        try (var executor = Executors.newVirtualThreadPerTaskExecutor()) {
            TraceContext captured =
                    executor.submit(ctx.wrap(TraceContext::current)).get();
            assertEquals(ctx, captured);

            AtomicReference<TraceContext> fromRunnable = new AtomicReference<>();
            executor.submit(ctx.wrap(() -> fromRunnable.set(TraceContext.current())))
                    .get();
            assertEquals(ctx, fromRunnable.get());
        }
    }
}
