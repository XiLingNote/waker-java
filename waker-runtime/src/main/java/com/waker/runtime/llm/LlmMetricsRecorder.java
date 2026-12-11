package com.waker.runtime.llm;

import com.waker.common.limiter.PriorityLlmLimiter;
import io.micrometer.core.instrument.Counter;
import io.micrometer.core.instrument.Gauge;
import io.micrometer.core.instrument.MeterRegistry;
import io.micrometer.core.instrument.Timer;
import java.time.Duration;
import java.util.Locale;
import java.util.Objects;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * Optional Micrometer metrics collector for guarded LLM calls and concurrency permits.
 * Operates as a lightweight no-op when no {@link MeterRegistry} is present in the container.
 */
public final class LlmMetricsRecorder {

    public static final String METRIC_ACTIVE_CALLS = "waker.llm.calls.active";
    public static final String METRIC_AVAILABLE_PERMITS = "waker.llm.calls.available_permits";
    public static final String METRIC_TOTAL_CALLS = "waker.llm.calls.total";
    public static final String METRIC_CALL_DURATION = "waker.llm.calls.duration";

    private final MeterRegistry meterRegistry;
    private final AtomicInteger activeCalls = new AtomicInteger(0);

    public LlmMetricsRecorder(PriorityLlmLimiter limiter, MeterRegistry meterRegistry) {
        Objects.requireNonNull(limiter, "limiter must not be null");
        this.meterRegistry = meterRegistry;
        if (meterRegistry != null) {
            Gauge.builder(METRIC_ACTIVE_CALLS, activeCalls, AtomicInteger::get)
                    .description("Current number of active concurrent LLM calls")
                    .register(meterRegistry);
            Gauge.builder(METRIC_AVAILABLE_PERMITS, limiter, PriorityLlmLimiter::availablePermits)
                    .description("Available concurrency permits for LLM calls")
                    .register(meterRegistry);
        }
    }

    public static LlmMetricsRecorder noop(PriorityLlmLimiter limiter) {
        return new LlmMetricsRecorder(limiter, null);
    }

    public void onCallStarted() {
        activeCalls.incrementAndGet();
    }

    public void onCallFinished(
            String modelName, PriorityLlmLimiter.Priority priority, String outcome, long durationNanos) {
        activeCalls.decrementAndGet();
        recordCounterAndTimer(modelName, priority, outcome, durationNanos);
    }

    public void onCallRejected(String modelName, PriorityLlmLimiter.Priority priority, long durationNanos) {
        recordCounterAndTimer(modelName, priority, "rejected", durationNanos);
    }

    public int activeCalls() {
        return activeCalls.get();
    }

    private void recordCounterAndTimer(
            String modelName, PriorityLlmLimiter.Priority priority, String outcome, long durationNanos) {
        if (meterRegistry == null) {
            return;
        }
        String safeModel = (modelName == null || modelName.isBlank()) ? "unknown" : modelName;
        String safePriority = priority == null ? "foreground" : priority.name().toLowerCase(Locale.ROOT);
        String safeOutcome = (outcome == null || outcome.isBlank()) ? "unknown" : outcome;
        Counter.builder(METRIC_TOTAL_CALLS)
                .description("Total number of LLM calls executed through PriorityGuardedModel")
                .tag("model", safeModel)
                .tag("priority", safePriority)
                .tag("outcome", safeOutcome)
                .register(meterRegistry)
                .increment();
        Timer.builder(METRIC_CALL_DURATION)
                .description("Latency of LLM calls executed through PriorityGuardedModel")
                .tag("model", safeModel)
                .tag("priority", safePriority)
                .tag("outcome", safeOutcome)
                .register(meterRegistry)
                .record(Duration.ofNanos(Math.max(0L, durationNanos)));
    }
}
