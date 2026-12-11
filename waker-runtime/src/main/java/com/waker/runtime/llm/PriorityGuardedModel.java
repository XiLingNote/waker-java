package com.waker.runtime.llm;

import com.waker.common.limiter.PriorityLlmLimiter;
import io.agentscope.core.message.Msg;
import io.agentscope.core.model.ChatResponse;
import io.agentscope.core.model.GenerateOptions;
import io.agentscope.core.model.Model;
import io.agentscope.core.model.ToolSchema;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.concurrent.atomic.AtomicBoolean;
import reactor.core.publisher.Flux;
import reactor.core.publisher.SignalType;

/**
 * {@link Model} decorator enforcing {@link PriorityLlmLimiter}, stripping LiteLLM-incompatible
 * {@code reasoning_effort} options before dispatch, and recording optional Micrometer metrics.
 */
public final class PriorityGuardedModel implements Model {

    private final Model delegate;
    private final PriorityLlmLimiter limiter;
    private final long acquireTimeoutMillis;
    private final boolean stripReasoningEffort;
    private final LlmMetricsRecorder metricsRecorder;

    public PriorityGuardedModel(
            Model delegate,
            PriorityLlmLimiter limiter,
            long acquireTimeoutMillis,
            boolean stripReasoningEffort,
            LlmMetricsRecorder metricsRecorder) {
        this.delegate = Objects.requireNonNull(delegate, "delegate must not be null");
        this.limiter = Objects.requireNonNull(limiter, "limiter must not be null");
        if (acquireTimeoutMillis < 1L) {
            throw new IllegalArgumentException("acquireTimeoutMillis must be >= 1");
        }
        this.acquireTimeoutMillis = acquireTimeoutMillis;
        this.stripReasoningEffort = stripReasoningEffort;
        this.metricsRecorder = metricsRecorder != null ? metricsRecorder : LlmMetricsRecorder.noop(limiter);
    }

    @Override
    public Flux<ChatResponse> stream(List<Msg> messages, List<ToolSchema> tools, GenerateOptions options) {
        return Flux.deferContextual(contextView -> {
            PriorityLlmLimiter.Priority priority = LlmPriorityContext.resolve(contextView);
            long startNanos = System.nanoTime();
            PriorityLlmLimiter.Permit permit;
            try {
                permit = limiter.acquire(priority, acquireTimeoutMillis);
            } catch (RuntimeException ex) {
                metricsRecorder.onCallRejected(getModelName(), priority, System.nanoTime() - startNanos);
                return Flux.error(ex);
            }

            metricsRecorder.onCallStarted();
            AtomicBoolean released = new AtomicBoolean(false);
            GenerateOptions effectiveOptions = stripReasoningEffort ? sanitizeOptions(options) : options;

            Flux<ChatResponse> upstream;
            try {
                upstream = delegate.stream(messages, tools, effectiveOptions);
            } catch (RuntimeException ex) {
                releasePermitOnce(released, permit, priority, "error", startNanos);
                return Flux.error(ex);
            }

            return upstream.doFinally(
                    signalType -> releasePermitOnce(released, permit, priority, mapOutcome(signalType), startNanos));
        });
    }

    @Override
    public String getModelName() {
        return delegate.getModelName();
    }

    @Override
    public boolean supportsNativeStructuredOutput() {
        return delegate.supportsNativeStructuredOutput();
    }

    @Override
    public boolean supportsNativeStructuredOutputWithTools() {
        return delegate.supportsNativeStructuredOutputWithTools();
    }

    @Override
    public boolean supportsToolChoiceSpecific() {
        return delegate.supportsToolChoiceSpecific();
    }

    @Override
    public int getContextWindowSize() {
        return delegate.getContextWindowSize();
    }

    private void releasePermitOnce(
            AtomicBoolean released,
            PriorityLlmLimiter.Permit permit,
            PriorityLlmLimiter.Priority priority,
            String outcome,
            long startNanos) {
        if (released.compareAndSet(false, true)) {
            try {
                permit.close();
            } finally {
                metricsRecorder.onCallFinished(getModelName(), priority, outcome, System.nanoTime() - startNanos);
            }
        }
    }

    private static String mapOutcome(SignalType signalType) {
        if (signalType == SignalType.ON_COMPLETE) {
            return "success";
        }
        if (signalType == SignalType.CANCEL) {
            return "cancelled";
        }
        return "error";
    }

    static GenerateOptions sanitizeOptions(GenerateOptions options) {
        if (options == null) {
            return null;
        }
        Map<String, Object> bodyParams = options.getAdditionalBodyParams();
        boolean hasForbiddenBodyParam = containsForbiddenKey(bodyParams);
        if (options.getReasoningEffort() == null && !hasForbiddenBodyParam) {
            return options;
        }

        GenerateOptions.Builder builder = GenerateOptions.builder()
                .apiKey(options.getApiKey())
                .baseUrl(options.getBaseUrl())
                .endpointPath(options.getEndpointPath())
                .modelName(options.getModelName())
                .stream(options.getStream())
                .temperature(options.getTemperature())
                .topP(options.getTopP())
                .maxTokens(options.getMaxTokens())
                .maxCompletionTokens(options.getMaxCompletionTokens())
                .frequencyPenalty(options.getFrequencyPenalty())
                .presencePenalty(options.getPresencePenalty())
                .thinkingBudget(options.getThinkingBudget())
                .executionConfig(options.getExecutionConfig())
                .toolChoice(options.getToolChoice())
                .topK(options.getTopK())
                .seed(options.getSeed())
                .cacheControl(options.getCacheControl())
                .parallelToolCalls(options.getParallelToolCalls())
                .responseFormat(options.getResponseFormat());

        if (options.getAdditionalHeaders() != null
                && !options.getAdditionalHeaders().isEmpty()) {
            builder.additionalHeaders(options.getAdditionalHeaders());
        }
        if (options.getAdditionalQueryParams() != null
                && !options.getAdditionalQueryParams().isEmpty()) {
            builder.additionalQueryParams(options.getAdditionalQueryParams());
        }
        if (bodyParams != null && !bodyParams.isEmpty()) {
            Map<String, Object> sanitizedParams = sanitizeMap(bodyParams);
            if (!sanitizedParams.isEmpty()) {
                builder.additionalBodyParams(sanitizedParams);
            }
        }
        return builder.build();
    }

    @SuppressWarnings("unchecked")
    private static boolean containsForbiddenKey(Map<?, ?> map) {
        if (map == null || map.isEmpty()) {
            return false;
        }
        for (Map.Entry<?, ?> entry : map.entrySet()) {
            if (LlmRequestBodySanitizer.FORBIDDEN_FIELD.equals(entry.getKey())) {
                return true;
            }
            Object value = entry.getValue();
            if (value instanceof Map<?, ?> nested && containsForbiddenKey(nested)) {
                return true;
            }
        }
        return false;
    }

    private static Map<String, Object> sanitizeMap(Map<String, Object> source) {
        Map<String, Object> result = new LinkedHashMap<>();
        for (Map.Entry<String, Object> entry : source.entrySet()) {
            if (LlmRequestBodySanitizer.FORBIDDEN_FIELD.equals(entry.getKey())) {
                continue;
            }
            Object value = entry.getValue();
            if (value instanceof Map<?, ?> nested) {
                Map<String, Object> nestedStringMap = new LinkedHashMap<>();
                for (Map.Entry<?, ?> nestedEntry : nested.entrySet()) {
                    if (nestedEntry.getKey() != null) {
                        nestedStringMap.put(nestedEntry.getKey().toString(), nestedEntry.getValue());
                    }
                }
                result.put(entry.getKey(), sanitizeMap(nestedStringMap));
            } else {
                result.put(entry.getKey(), value);
            }
        }
        return result;
    }
}
