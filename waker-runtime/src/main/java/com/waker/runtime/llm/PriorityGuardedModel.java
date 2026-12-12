package com.waker.runtime.llm;

import com.waker.common.limiter.PriorityLlmLimiter;
import com.waker.runtime.agent.RunUsageAccumulator;
import com.waker.runtime.agent.WakerSessionContextHook;
import io.agentscope.core.agent.AgentBase;
import io.agentscope.core.agent.RuntimeContext;
import io.agentscope.core.message.ContentBlock;
import io.agentscope.core.message.Msg;
import io.agentscope.core.message.TextBlock;
import io.agentscope.core.message.ThinkingBlock;
import io.agentscope.core.model.ChatResponse;
import io.agentscope.core.model.ChatUsage;
import io.agentscope.core.model.GenerateOptions;
import io.agentscope.core.model.Model;
import io.agentscope.core.model.ToolSchema;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.AtomicReference;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import reactor.core.publisher.Flux;
import reactor.core.publisher.SignalType;
import reactor.util.context.ContextView;

/**
 * {@link Model} decorator enforcing {@link PriorityLlmLimiter}, stripping LiteLLM-incompatible
 * {@code reasoning_effort} options before dispatch, supporting optional fallback models on transient upstream
 * failures (before visible content is emitted), and recording optional Micrometer metrics.
 */
public final class PriorityGuardedModel implements Model {

    private static final Logger log = LoggerFactory.getLogger(PriorityGuardedModel.class);

    private final Model delegate;
    private final PriorityLlmLimiter limiter;
    private final long acquireTimeoutMillis;
    private final boolean stripReasoningEffort;
    private final LlmMetricsRecorder metricsRecorder;
    private final List<String> fallbackModels;

    public PriorityGuardedModel(
            Model delegate,
            PriorityLlmLimiter limiter,
            long acquireTimeoutMillis,
            boolean stripReasoningEffort,
            LlmMetricsRecorder metricsRecorder) {
        this(delegate, limiter, acquireTimeoutMillis, stripReasoningEffort, metricsRecorder, List.of());
    }

    public PriorityGuardedModel(
            Model delegate,
            PriorityLlmLimiter limiter,
            long acquireTimeoutMillis,
            boolean stripReasoningEffort,
            LlmMetricsRecorder metricsRecorder,
            List<String> fallbackModels) {
        this.delegate = Objects.requireNonNull(delegate, "delegate must not be null");
        this.limiter = Objects.requireNonNull(limiter, "limiter must not be null");
        if (acquireTimeoutMillis < 1L) {
            throw new IllegalArgumentException("acquireTimeoutMillis must be >= 1");
        }
        this.acquireTimeoutMillis = acquireTimeoutMillis;
        this.stripReasoningEffort = stripReasoningEffort;
        this.metricsRecorder = metricsRecorder != null ? metricsRecorder : LlmMetricsRecorder.noop(limiter);
        this.fallbackModels = normalizeFallbackModels(fallbackModels);
    }

    @Override
    public Flux<ChatResponse> stream(List<Msg> messages, List<ToolSchema> tools, GenerateOptions options) {
        return Flux.deferContextual(contextView -> {
            PriorityLlmLimiter.Priority priority = LlmPriorityContext.resolve(contextView);
            String runtimeModelOverride = extractRuntimeModelOverride(contextView);
            String primaryModelName = resolveEffectiveModelName(options, runtimeModelOverride);
            RunUsageAccumulator usageAccumulator = extractRunUsageAccumulator(contextView);
            long estimatedInputTokens =
                    usageAccumulator != null ? RunUsageAccumulator.estimateTokensForMessages(messages) : 0L;
            AtomicLong observedInputTokens = new AtomicLong(0L);
            AtomicLong observedOutputTokens = new AtomicLong(0L);
            AtomicLong observedCachedTokens = new AtomicLong(0L);
            AtomicLong observedTotalTokens = new AtomicLong(0L);
            AtomicLong estimatedOutputTokens = new AtomicLong(0L);
            AtomicReference<String> activeModelName = new AtomicReference<>(primaryModelName);
            long startNanos = System.nanoTime();
            PriorityLlmLimiter.Permit permit;
            try {
                permit = limiter.acquire(priority, acquireTimeoutMillis);
            } catch (RuntimeException ex) {
                metricsRecorder.onCallRejected(primaryModelName, priority, System.nanoTime() - startNanos);
                return Flux.error(ex);
            }

            metricsRecorder.onCallStarted();
            AtomicBoolean released = new AtomicBoolean(false);
            GenerateOptions primaryOptions = applyModelOverrideAndSanitize(options, runtimeModelOverride);
            List<String> candidateModels = buildCandidateModels(primaryModelName);

            Runnable finalizeSuccess = () -> finalizeCallOnce(
                    released,
                    permit,
                    activeModelName.get(),
                    priority,
                    "success",
                    startNanos,
                    usageAccumulator,
                    observedInputTokens,
                    observedOutputTokens,
                    observedCachedTokens,
                    observedTotalTokens,
                    estimatedInputTokens,
                    estimatedOutputTokens);
            Runnable finalizeError = () -> finalizeCallOnce(
                    released,
                    permit,
                    activeModelName.get(),
                    priority,
                    "error",
                    startNanos,
                    usageAccumulator,
                    observedInputTokens,
                    observedOutputTokens,
                    observedCachedTokens,
                    observedTotalTokens,
                    estimatedInputTokens,
                    estimatedOutputTokens);
            Runnable finalizeCancel = () -> finalizeCallOnce(
                    released,
                    permit,
                    activeModelName.get(),
                    priority,
                    "cancelled",
                    startNanos,
                    usageAccumulator,
                    observedInputTokens,
                    observedOutputTokens,
                    observedCachedTokens,
                    observedTotalTokens,
                    estimatedInputTokens,
                    estimatedOutputTokens);

            return streamWithFallback(
                            messages,
                            tools,
                            primaryOptions,
                            candidateModels,
                            0,
                            null,
                            activeModelName,
                            usageAccumulator,
                            observedInputTokens,
                            observedOutputTokens,
                            observedCachedTokens,
                            observedTotalTokens,
                            estimatedOutputTokens)
                    // Release permit BEFORE propagating terminal signals to downstream subscribers so callers
                    // resuming on another thread immediately see the freed concurrency slot.
                    .doOnComplete(finalizeSuccess)
                    .doOnError(ignored -> finalizeError.run())
                    .doOnCancel(finalizeCancel)
                    .doFinally(signalType -> finalizeCallOnce(
                            released,
                            permit,
                            activeModelName.get(),
                            priority,
                            mapOutcome(signalType),
                            startNanos,
                            usageAccumulator,
                            observedInputTokens,
                            observedOutputTokens,
                            observedCachedTokens,
                            observedTotalTokens,
                            estimatedInputTokens,
                            estimatedOutputTokens));
        });
    }

    private void finalizeCallOnce(
            AtomicBoolean released,
            PriorityLlmLimiter.Permit permit,
            String reportedModel,
            PriorityLlmLimiter.Priority priority,
            String outcome,
            long startNanos,
            RunUsageAccumulator usageAccumulator,
            AtomicLong observedInputTokens,
            AtomicLong observedOutputTokens,
            AtomicLong observedCachedTokens,
            AtomicLong observedTotalTokens,
            long estimatedInputTokens,
            AtomicLong estimatedOutputTokens) {
        if (!released.compareAndSet(false, true)) {
            return;
        }
        try {
            if (usageAccumulator != null) {
                long obsIn = observedInputTokens.get();
                long obsOut = observedOutputTokens.get();
                long obsCached = observedCachedTokens.get();
                long obsTotal = observedTotalTokens.get();
                if (obsIn > 0L || obsOut > 0L || obsTotal > 0L) {
                    usageAccumulator.recordLlmCall(reportedModel, obsIn, obsOut, obsCached, obsTotal, false);
                } else if ("success".equals(outcome) || estimatedOutputTokens.get() > 0L || estimatedInputTokens > 0L) {
                    long estOut = estimatedOutputTokens.get();
                    usageAccumulator.recordLlmCall(
                            reportedModel, estimatedInputTokens, estOut, 0L, estimatedInputTokens + estOut, true);
                }
            }
        } finally {
            try {
                permit.close();
            } finally {
                metricsRecorder.onCallFinished(reportedModel, priority, outcome, System.nanoTime() - startNanos);
            }
        }
    }

    private Flux<ChatResponse> streamWithFallback(
            List<Msg> messages,
            List<ToolSchema> tools,
            GenerateOptions primaryOptions,
            List<String> candidateModels,
            int attemptIndex,
            Throwable primaryTransientFailure,
            AtomicReference<String> activeModelName,
            RunUsageAccumulator usageAccumulator,
            AtomicLong observedInputTokens,
            AtomicLong observedOutputTokens,
            AtomicLong observedCachedTokens,
            AtomicLong observedTotalTokens,
            AtomicLong estimatedOutputTokens) {
        String currentModel = candidateModels.get(attemptIndex);
        activeModelName.set(currentModel);
        GenerateOptions attemptOptions = attemptIndex == 0
                ? primaryOptions
                : applyFallbackModelOverride(primaryOptions, currentModel, stripReasoningEffort);
        AtomicBoolean visibleContentEmitted = new AtomicBoolean(false);

        return Flux.defer(() -> delegate.stream(messages, tools, attemptOptions))
                .doOnNext(resp -> {
                    if (hasVisibleContent(resp)) {
                        visibleContentEmitted.set(true);
                    }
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
                        estimatedOutputTokens.addAndGet(RunUsageAccumulator.estimateTokensForBlocks(resp.getContent()));
                    }
                })
                .onErrorResume(err -> {
                    Throwable unwrapped = LlmTransientErrorClassifier.unwrapRetryExhausted(err);
                    boolean transientFailure = LlmTransientErrorClassifier.isRetryable(unwrapped);
                    boolean canFallback = !visibleContentEmitted.get()
                            && attemptIndex + 1 < candidateModels.size()
                            && (transientFailure
                                    || (attemptIndex > 0 && LlmTransientErrorClassifier.isModelNotFound(unwrapped)));
                    if (canFallback) {
                        Throwable preservedFailure =
                                primaryTransientFailure != null ? primaryTransientFailure : unwrapped;
                        String nextModel = candidateModels.get(attemptIndex + 1);
                        log.warn(
                                "LLM model '{}' failed before emitting visible content ({}); falling back to '{}' "
                                        + "(fallback {}/{})",
                                currentModel,
                                unwrapped.getMessage(),
                                nextModel,
                                attemptIndex + 1,
                                candidateModels.size() - 1);
                        observedInputTokens.set(0L);
                        observedOutputTokens.set(0L);
                        observedCachedTokens.set(0L);
                        observedTotalTokens.set(0L);
                        estimatedOutputTokens.set(0L);
                        return streamWithFallback(
                                messages,
                                tools,
                                primaryOptions,
                                candidateModels,
                                attemptIndex + 1,
                                preservedFailure,
                                activeModelName,
                                usageAccumulator,
                                observedInputTokens,
                                observedOutputTokens,
                                observedCachedTokens,
                                observedTotalTokens,
                                estimatedOutputTokens);
                    }
                    if (attemptIndex > 0
                            && primaryTransientFailure != null
                            && LlmTransientErrorClassifier.isModelNotFound(unwrapped)) {
                        log.warn(
                                "Fallback model '{}' was not found ({}); surfacing original upstream failure",
                                currentModel,
                                unwrapped.getMessage());
                        return Flux.error(primaryTransientFailure);
                    }
                    return Flux.error(unwrapped);
                });
    }

    private List<String> buildCandidateModels(String primaryModelName) {
        List<String> candidates = new ArrayList<>(1 + fallbackModels.size());
        candidates.add(primaryModelName);
        for (String fallback : fallbackModels) {
            if (!Objects.equals(primaryModelName, fallback)) {
                candidates.add(fallback);
            }
        }
        return candidates;
    }

    private static List<String> normalizeFallbackModels(List<String> raw) {
        if (raw == null || raw.isEmpty()) {
            return List.of();
        }
        LinkedHashSet<String> cleaned = new LinkedHashSet<>();
        for (String item : raw) {
            if (item == null || item.isBlank()) {
                continue;
            }
            for (String token : item.split(",")) {
                String trimmed = token.trim();
                if (!trimmed.isEmpty()) {
                    cleaned.add(trimmed);
                }
            }
        }
        return cleaned.isEmpty() ? List.of() : List.copyOf(cleaned);
    }

    private static GenerateOptions applyFallbackModelOverride(
            GenerateOptions baseOptions, String fallbackModel, boolean stripReasoningEffort) {
        if (baseOptions == null) {
            return GenerateOptions.builder().modelName(fallbackModel).build();
        }
        return copyOptionsWithModelName(baseOptions, fallbackModel, stripReasoningEffort);
    }

    private static boolean hasVisibleContent(ChatResponse response) {
        if (response == null
                || response.getContent() == null
                || response.getContent().isEmpty()) {
            return false;
        }
        for (ContentBlock block : response.getContent()) {
            if (block == null) {
                continue;
            }
            if (block instanceof TextBlock textBlock) {
                if (textBlock.getText() != null && !textBlock.getText().isEmpty()) {
                    return true;
                }
                continue;
            }
            if (block instanceof ThinkingBlock thinkingBlock) {
                if (thinkingBlock.getThinking() != null
                        && !thinkingBlock.getThinking().isEmpty()) {
                    return true;
                }
                continue;
            }
            return true;
        }
        return false;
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

    private String resolveEffectiveModelName(GenerateOptions options, String runtimeModelOverride) {
        if (options != null
                && options.getModelName() != null
                && !options.getModelName().isBlank()) {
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
        if (sanitized != null
                && sanitized.getModelName() != null
                && !sanitized.getModelName().isBlank()) {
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
