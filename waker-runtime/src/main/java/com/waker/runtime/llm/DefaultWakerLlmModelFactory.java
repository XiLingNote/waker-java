package com.waker.runtime.llm;

import com.waker.common.limiter.PriorityLlmLimiter;
import com.waker.runtime.config.WakerRuntimeProperties;
import io.agentscope.core.model.ExecutionConfig;
import io.agentscope.core.model.GenerateOptions;
import io.agentscope.core.model.Model;
import io.agentscope.core.model.transport.HttpTransport;
import io.agentscope.extensions.model.openai.OpenAIChatModel;
import java.time.Duration;
import java.util.Objects;

/**
 * Default {@link WakerLlmModelFactory} producing LiteLLM-compatible {@link OpenAIChatModel} instances wrapped in
 * {@link PriorityGuardedModel} and backed by {@link SanitizingHttpTransport}.
 */
public final class DefaultWakerLlmModelFactory implements WakerLlmModelFactory {

    private static final Duration DEFAULT_MODEL_TIMEOUT = Duration.ofMinutes(5);

    private final WakerRuntimeProperties properties;
    private final PriorityLlmLimiter limiter;
    private final HttpTransport httpTransport;
    private final LlmMetricsRecorder metricsRecorder;

    public DefaultWakerLlmModelFactory(
            WakerRuntimeProperties properties,
            PriorityLlmLimiter limiter,
            HttpTransport httpTransport,
            LlmMetricsRecorder metricsRecorder) {
        this.properties = Objects.requireNonNull(properties, "properties must not be null");
        this.limiter = Objects.requireNonNull(limiter, "limiter must not be null");
        this.httpTransport = Objects.requireNonNull(httpTransport, "httpTransport must not be null");
        this.metricsRecorder = metricsRecorder != null ? metricsRecorder : LlmMetricsRecorder.noop(limiter);
    }

    @Override
    public Model createModel(String modelName) {
        WakerRuntimeProperties.LlmProperties llmProps = properties.llm();
        String effectiveModel =
                (modelName == null || modelName.isBlank()) ? properties.defaultModel() : modelName.trim();

        if (llmProps.isMockEnabled()) {
            return new PriorityGuardedModel(
                    new MockChatModel(effectiveModel),
                    limiter,
                    llmProps.acquireTimeoutMillis(),
                    llmProps.isStripReasoningEffort(),
                    metricsRecorder,
                    llmProps.fallbackModels());
        }

        ExecutionConfig executionConfig = ExecutionConfig.builder()
                .timeout(DEFAULT_MODEL_TIMEOUT)
                .maxAttempts(llmProps.maxAttempts())
                .initialBackoff(Duration.ofMillis(llmProps.retryInitialBackoffMillis()))
                .maxBackoff(Duration.ofMillis(llmProps.retryMaxBackoffMillis()))
                .backoffMultiplier(2.0)
                .retryOn(LlmTransientErrorClassifier::isRetryable)
                .build();

        OpenAIChatModel.Builder builder =
                OpenAIChatModel.builder()
                        .baseUrl(llmProps.baseUrl())
                        .apiKey(llmProps.apiKey())
                        .modelName(effectiveModel)
                        .stream(llmProps.isStream())
                        .generateOptions(GenerateOptions.builder()
                                .executionConfig(executionConfig)
                                .build())
                        .httpTransport(httpTransport);

        if (llmProps.endpointPath() != null && !llmProps.endpointPath().isBlank()) {
            builder.endpointPath(llmProps.endpointPath());
        }

        Model openAiModel = builder.build();
        return new PriorityGuardedModel(
                openAiModel,
                limiter,
                llmProps.acquireTimeoutMillis(),
                llmProps.isStripReasoningEffort(),
                metricsRecorder,
                llmProps.fallbackModels());
    }
}
