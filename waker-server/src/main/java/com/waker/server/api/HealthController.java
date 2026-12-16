package com.waker.server.api;

import com.waker.common.limiter.PriorityLlmLimiter;
import com.waker.common.trace.TraceContext;
import com.waker.runtime.config.WakerRuntimeProperties;
import com.waker.runtime.llm.DefaultWakerLlmModelFactory;
import com.waker.runtime.llm.LlmMetricsRecorder;
import com.waker.runtime.llm.WakerLlmModelFactory;
import com.waker.server.config.WakerStartupConfigValidator;
import java.util.LinkedHashMap;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.data.redis.connection.RedisConnection;
import org.springframework.data.redis.connection.RedisConnectionFactory;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

/**
 * Health and readiness endpoints exposing live database/Redis/LLM dependency readiness,
 * LLM concurrency permits, active calls, default model, and trace ID.
 */
@RestController
@RequestMapping("/api")
public class HealthController {

    private final PriorityLlmLimiter llmLimiter;
    private final WakerRuntimeProperties runtimeProperties;
    private final LlmMetricsRecorder metricsRecorder;
    private final JdbcTemplate jdbcTemplate;
    private final StringRedisTemplate redisTemplate;
    private final WakerLlmModelFactory modelFactory;

    public HealthController(
            PriorityLlmLimiter llmLimiter,
            WakerRuntimeProperties runtimeProperties,
            LlmMetricsRecorder metricsRecorder) {
        this(llmLimiter, runtimeProperties, metricsRecorder, null, null, null);
    }

    @Autowired
    public HealthController(
            PriorityLlmLimiter llmLimiter,
            WakerRuntimeProperties runtimeProperties,
            LlmMetricsRecorder metricsRecorder,
            ObjectProvider<JdbcTemplate> jdbcTemplateProvider,
            ObjectProvider<StringRedisTemplate> redisTemplateProvider,
            ObjectProvider<WakerLlmModelFactory> modelFactoryProvider) {
        this.llmLimiter = Objects.requireNonNull(llmLimiter, "llmLimiter must not be null");
        this.runtimeProperties = Objects.requireNonNull(runtimeProperties, "runtimeProperties must not be null");
        this.metricsRecorder = Objects.requireNonNull(metricsRecorder, "metricsRecorder must not be null");
        this.jdbcTemplate = jdbcTemplateProvider != null ? jdbcTemplateProvider.getIfAvailable() : null;
        this.redisTemplate = redisTemplateProvider != null ? redisTemplateProvider.getIfAvailable() : null;
        this.modelFactory = modelFactoryProvider != null ? modelFactoryProvider.getIfAvailable() : null;
    }

    @GetMapping("/health")
    public Map<String, Object> health() {
        return buildLivenessPayload();
    }

    @GetMapping("/health/ready")
    public ResponseEntity<Map<String, Object>> ready() {
        Map<String, Object> checks = new LinkedHashMap<>();
        boolean allReady = true;

        allReady &= probeStorage(checks);
        allReady &= probeStateStore(checks);
        allReady &= probeLlmReadiness(checks);

        Map<String, Object> payload = new LinkedHashMap<>();
        payload.put("status", allReady ? "UP" : "DOWN");
        payload.put("service", "waker-java");
        payload.put("ready", allReady);
        payload.put("availableLlmPermits", llmLimiter.availablePermits());
        payload.put("activeLlmCalls", metricsRecorder.activeCalls());
        payload.put("defaultModel", runtimeProperties.defaultModel());
        payload.put("llmMockEnabled", runtimeProperties.llm().isMockEnabled());
        payload.put("checks", checks);
        String traceId = TraceContext.current().traceId();
        if (traceId != null) {
            payload.put("traceId", traceId);
        }
        return ResponseEntity.status(allReady ? HttpStatus.OK : HttpStatus.SERVICE_UNAVAILABLE)
                .body(payload);
    }

    private Map<String, Object> buildLivenessPayload() {
        Map<String, Object> payload = new LinkedHashMap<>();
        payload.put("status", "UP");
        payload.put("service", "waker-java");
        payload.put("availableLlmPermits", llmLimiter.availablePermits());
        payload.put("activeLlmCalls", metricsRecorder.activeCalls());
        payload.put("defaultModel", runtimeProperties.defaultModel());
        payload.put("llmMockEnabled", runtimeProperties.llm().isMockEnabled());
        String traceId = TraceContext.current().traceId();
        if (traceId != null) {
            payload.put("traceId", traceId);
        }
        return payload;
    }

    private boolean probeStorage(Map<String, Object> checks) {
        if (jdbcTemplate == null) {
            checks.put("storage", Map.of("status", "UP", "mode", "memory"));
            return true;
        }
        try {
            Integer result = jdbcTemplate.queryForObject("SELECT 1", Integer.class);
            boolean ok = result != null && result == 1;
            checks.put("storage", Map.of("status", ok ? "UP" : "DOWN", "mode", "jdbc"));
            return ok;
        } catch (Exception ex) {
            checks.put(
                    "storage",
                    Map.of(
                            "status",
                            "DOWN",
                            "mode",
                            "jdbc",
                            "error",
                            ex.getClass().getSimpleName()));
            return false;
        }
    }

    private boolean probeStateStore(Map<String, Object> checks) {
        String stateStoreType = runtimeProperties.stateStore().type().trim().toLowerCase(Locale.ROOT);
        if (!"redis".equals(stateStoreType)) {
            checks.put("stateStore", Map.of("status", "UP", "type", stateStoreType));
            return true;
        }
        if (redisTemplate == null) {
            checks.put("stateStore", Map.of("status", "DOWN", "type", "redis", "error", "MissingStringRedisTemplate"));
            return false;
        }
        try {
            RedisConnectionFactory factory = redisTemplate.getConnectionFactory();
            if (factory == null) {
                checks.put(
                        "stateStore",
                        Map.of("status", "DOWN", "type", "redis", "error", "MissingRedisConnectionFactory"));
                return false;
            }
            try (RedisConnection connection = factory.getConnection()) {
                String pong = connection.ping();
                boolean ok = pong != null && "PONG".equalsIgnoreCase(pong.trim());
                checks.put("stateStore", Map.of("status", ok ? "UP" : "DOWN", "type", "redis"));
                return ok;
            }
        } catch (Exception ex) {
            checks.put(
                    "stateStore",
                    Map.of(
                            "status",
                            "DOWN",
                            "type",
                            "redis",
                            "error",
                            ex.getClass().getSimpleName()));
            return false;
        }
    }

    private boolean probeLlmReadiness(Map<String, Object> checks) {
        WakerRuntimeProperties.LlmProperties llm = runtimeProperties.llm();
        if (llm.isMockEnabled()) {
            checks.put("llm", Map.of("status", "UP", "mode", "mock"));
            return true;
        }
        if (modelFactory != null && !(modelFactory instanceof DefaultWakerLlmModelFactory)) {
            checks.put("llm", Map.of("status", "UP", "mode", "custom"));
            return true;
        }
        boolean validUrl = WakerStartupConfigValidator.isValidHttpUrl(llm.baseUrl());
        boolean placeholderKey = WakerStartupConfigValidator.isExamplePlaceholder(llm.apiKey());
        boolean missingRequiredKey =
                llm.isRequireApiKey() && (llm.apiKey() == null || llm.apiKey().isBlank());
        if (!validUrl || placeholderKey || missingRequiredKey) {
            String reason = !validUrl
                    ? "InvalidBaseUrl"
                    : (placeholderKey ? "UneditedPlaceholderApiKey" : "MissingRequiredApiKey");
            checks.put("llm", Map.of("status", "DOWN", "mode", "gateway", "error", reason));
            return false;
        }
        checks.put(
                "llm",
                Map.of(
                        "status",
                        "UP",
                        "mode",
                        "gateway",
                        "apiKeyConfigured",
                        llm.apiKey() != null && !llm.apiKey().isBlank()));
        return true;
    }
}
