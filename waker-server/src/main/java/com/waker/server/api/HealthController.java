package com.waker.server.api;

import com.waker.common.limiter.PriorityLlmLimiter;
import com.waker.common.trace.TraceContext;
import com.waker.runtime.config.WakerRuntimeProperties;
import com.waker.runtime.llm.LlmMetricsRecorder;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Objects;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

/**
 * Health and readiness endpoints exposing LLM concurrency permits, active calls, default model, and trace ID.
 */
@RestController
@RequestMapping("/api")
public class HealthController {

    private final PriorityLlmLimiter llmLimiter;
    private final WakerRuntimeProperties runtimeProperties;
    private final LlmMetricsRecorder metricsRecorder;

    public HealthController(
            PriorityLlmLimiter llmLimiter,
            WakerRuntimeProperties runtimeProperties,
            LlmMetricsRecorder metricsRecorder) {
        this.llmLimiter = Objects.requireNonNull(llmLimiter, "llmLimiter must not be null");
        this.runtimeProperties = Objects.requireNonNull(runtimeProperties, "runtimeProperties must not be null");
        this.metricsRecorder = Objects.requireNonNull(metricsRecorder, "metricsRecorder must not be null");
    }

    @GetMapping("/health")
    public Map<String, Object> health() {
        return buildHealthPayload(false);
    }

    @GetMapping("/health/ready")
    public Map<String, Object> ready() {
        return buildHealthPayload(true);
    }

    private Map<String, Object> buildHealthPayload(boolean includeReady) {
        Map<String, Object> payload = new LinkedHashMap<>();
        payload.put("status", "UP");
        payload.put("service", "waker-java");
        if (includeReady) {
            payload.put("ready", true);
        }
        payload.put("availableLlmPermits", llmLimiter.availablePermits());
        payload.put("activeLlmCalls", metricsRecorder.activeCalls());
        payload.put("defaultModel", runtimeProperties.defaultModel());
        String traceId = TraceContext.current().traceId();
        if (traceId != null) {
            payload.put("traceId", traceId);
        }
        return payload;
    }
}
