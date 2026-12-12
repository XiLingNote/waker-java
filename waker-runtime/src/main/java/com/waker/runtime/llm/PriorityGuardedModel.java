package com.waker.runtime.llm;

import com.waker.common.limiter.PriorityLlmLimiter;
import com.waker.runtime.agent.RunUsageAccumulator;
import com.waker.runtime.agent.WakerSessionContextHook;
import io.agentscope.core.agent.AgentBase;
import io.agentscope.core.agent.RuntimeContext;
import io.agentscope.core.message.Msg;
import io.agentscope.core.model.ChatResponse;
import io.agentscope.core.model.ChatUsage;
import io.agentscope.core.model.GenerateOptions;
import io.agentscope.core.model.Model;
import io.agentscope.core.model.ToolSchema;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicLong;
import reactor.core.publisher.Flux;
import reactor.core.publisher.SignalType;
import reactor.util.context.ContextView;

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
            String runtimeModelOverride = extractRuntimeModelOverride(contextView);
            String effectiveModelName = resolveEffectiveModelName(options, runtimeModelOverride);
            RunUsageAccumulator usageAccumulator = extractRunUsageAccumulator(contextView);
            long estimatedInputTokens = usageAccumulator != null ? RunUsageAccumulator.estimateTokensForMessages(messages) : 0L;
            AtomicLong observedInputTokens = new AtomicLong(0L);
            AtomicLong observedOutputTokens = new AtomicLong(0L);
            AtomicLong observedCachedTokens = new AtomicLong(0L);
            AtomicLong observedTotalTokens = new AtomicLong(0L);
            AtomicLong estimatedOutputTokens = new AtomicLong(0L);
            long startNanos = System.nanoTime();
            PriorityLlmLimiter.Permit permit;
            try {
                permit = limiter.acquire(priority, acquireTimeoutMillis);
            } catch (RuntimeException ex) {
                metricsRecorder.onCallRejected(effectiveModelName, priority, System.nanoTime() - startNanos);
                return Flux.error(ex);
            }

            metricsRecorder.onCallStarted();
            AtomicBoolean released = new AtomicBoolean(false);
            GenerateOptions effectiveOptions = applyModelOverrideAndSanitize(options, runtimeModelOverride);

            Flux<ChatResponse> upstream;
            try {
                upstream = delegate.stream(messages, tools, effectiveOptions);
            } catch (RuntimeException ex) {
                releasePermitOnce(released, permit, effectiveModelName, priority, "error", startNanos);
                return Flux.error(ex);
            }

            return upstream
                    .doOnNext(resp -> {
                        if (usageAccumulator == null || resp == null) {
                            return;
                        }
                        ChatUsage usage = resp.getUsage();
                        if (usage != null) {
                            updateMax(observedInputTokens, usage.getInputTokens());
                            updateMax(observedOutputTokens, usage.getOutputTokens());
                            updateMax(observedCachedTokens, usage.getCachedTokens());
                            updateMax(observedTotalTokens, usage.getTotalTokens());
                        }
                        if (resp.getContent() != null && !resp.getContent().isEmpty()) {
                            estimatedOutputTokens.addAndGet(
                                    RunUsageAccumulator.estimateTokensForBlocks(resp.getContent()));
                        }
                    })
                    .doFinally(signalType -> {
                        String outcome = mapOutcome(signalType);
                        if (usageAccumulator != null) {
                            long obsIn = observedInputTokens.get();
                            long obsOut = observedOutputTokens.get();
                            long obsCached = observedCachedTokens.get();
                            long obsTotal = observedTotalTokens.get();
                            if (obsIn > 0L || obsOut > 0L || obsTotal > 0L) {
                                usageAccumulator.recordLlmCall(
                                        effectiveModelName, obsIn, obsOut, obsCached, obsTotal, false);
                            } else if ("success".equals(outcome)
                                    || estimatedOutputTokens.get() > 0L
                                    || estimatedInputTokens > 0L) {
                                long estOut = estimatedOutputTokens.get();
                                usageAccumulator.recordLlmCall(
                                        effectiveModelName,
                                        estimatedInputTokens,
                                        estOut,
                                        0L,
                                        estimatedInputTokens + estOut,
                                        true);
                            }
                        }
                        releasePermitOnce(released, permit, effectiveModelName, priority, outcome, startNanos);
                    });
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
            String effectiveModelName,
            PriorityLlmLimiter.Priority priority,
            String outcome,
            long startNanos) {
        if (released.compareAndSet(false, true)) {
            try {
                permit.close();
            } finally {
                metricsRecorder.onCallFinished(effectiveModelName, priority, outcome, System.nanoTime() - startNanos);
            }
        }
    }

    private String resolveEffectiveModelName(GenerateOptions options, String runtimeModelOverride) {
        if (options != null && options.getModelName() != null && !options.getModelName().isBlank()) {
            return options.getModelName().trim();
        }
        if (runtimeModelOverride != null && !runtimeModelOverride.isBlank()) {
            return runtimeModelOverride;
        }
        return getModelName();
    }

    private GenerateOptions applyModelOverrideAndSanitize(GenerateOptions options, String runtimeModelOverride) {
        GenerateOptions sanitized = stripReasoningEffort ? sanitizeOptions(options) : options;
        if (runtimeModelOverride == null || runtimeModelOverride.isBlank()) {
            return sanitized;
        }
        if (sanitized != null && sanitized.getModelName() != null && !sanitized.getModelName().isBlank()) {
            return sanitized;
        }
        if (sanitized == null) {
            return GenerateOptions.builder().modelName(runtimeModelOverride).build();
        }
        return copyOptionsWithModelName(sanitized, runtimeModelOverride, stripReasoningEffort);
    }

    private static String extractRuntimeModelOverride(ContextView contextView) {
        if (contextView == null || !contextView.hasKey(AgentBase.RUNTIME_CONTEXT_KEY)) {
            return null;
        }
        Object val = contextView.get(AgentBase.RUNTIME_CONTEXT_KEY);
        if (!(val instanceof RuntimeContext rc)) {
            return null;
        }
        Object raw = rc.get(WakerSessionContextHook.CTX_KEY_MODEL_NAME);
        if (raw == null) {
            raw = rc.get("model_name");
        }
        if (raw == null) {
            return null;
        }
        String trimmed = String.valueOf(raw).trim();
        return trimmed.isEmpty() ? null : trimmed;
    }

    private static RunUsageAccumulator extractRunUsageAccumulator(ContextView contextView) {
        if (contextView == null || !contextView.hasKey(AgentBase.RUNTIME_CONTEXT_KEY)) {
            return null;
        }
        Object val = contextView.get(AgentBase.RUNTIME_CONTEXT_KEY);
        if (!(val instanceof RuntimeContext rc)) {
            return null;
        }
        Object raw = rc.get(WakerSessionContextHook.CTX_KEY_RUN_USAGE_ACCUMULATOR);
        return raw instanceof RunUsageAccumulator accumulator ? accumulator : null;
    }

    private static void updateMax(AtomicLong target, int candidate) {
        if (candidate <= 0) {
            return;
        }
        long val = candidate;
        target.accumulateAndGet(val, Math::max);
    }

    private static GenerateOptions copyOptionsWithModelName(
            GenerateOptions options, String modelNameOverride, boolean stripReasoningEffort) {
        GenerateOptions.Builder builder = GenerateOptions.builder()
                .apiKey(options.getApiKey())
                .baseUrl(options.getBaseUrl())
                .endpointPath(options.getEndpointPath())
                .modelName(modelNameOverride)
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
        if (!stripReasoningEffort && options.getReasoningEffort() != null) {
            builder.reasoningEffort(options.getReasoningEffort());
        }
        if (options.getAdditionalHeaders() != null
                && !options.getAdditionalHeaders().isEmpty()) {
            builder.additionalHeaders(options.getAdditionalHeaders());
        }
        if (options.getAdditionalQueryParams() != null
                && !options.getAdditionalQueryParams().isEmpty()) {
            builder.additionalQueryParams(options.getAdditionalQueryParams());
        }
        Map<String, Object> bodyParams = options.getAdditionalBodyParams();
        if (bodyParams != null && !bodyParams.isEmpty()) {
            Map<String, Object> effectiveParams = stripReasoningEffort ? sanitizeMap(bodyParams) : bodyParams;
            if (!effectiveParams.isEmpty()) {
                builder.additionalBodyParams(effectiveParams);
            }
        }
        return builder.build();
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
