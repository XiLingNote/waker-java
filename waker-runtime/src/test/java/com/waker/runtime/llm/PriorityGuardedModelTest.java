package com.waker.runtime.llm;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.waker.common.error.WakerException;
import com.waker.common.limiter.PriorityLlmLimiter;
import io.agentscope.core.message.Msg;
import io.agentscope.core.message.MsgRole;
import io.agentscope.core.message.TextBlock;
import io.agentscope.core.model.ChatResponse;
import io.agentscope.core.model.GenerateOptions;
import io.agentscope.core.model.Model;
import io.agentscope.core.model.ToolSchema;
import io.agentscope.extensions.model.openai.exception.OpenAIException;
import io.micrometer.core.instrument.Counter;
import io.micrometer.core.instrument.Gauge;
import io.micrometer.core.instrument.Timer;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.jupiter.api.Test;
import reactor.core.publisher.Flux;

class PriorityGuardedModelTest {

    @Test
    void enforcesPermitReleaseAndRecordsMicrometerMetricsOnSuccessErrorAndCancel() {
        PriorityLlmLimiter limiter = new PriorityLlmLimiter(2);
        SimpleMeterRegistry meterRegistry = new SimpleMeterRegistry();
        LlmMetricsRecorder metrics = new LlmMetricsRecorder(limiter, meterRegistry);

        Model successDelegate = new StubModel("gemini-3.5-flash-lite", (msgs, tools, opts) -> {
            assertEquals(1, limiter.availablePermits());
            assertEquals(1, metrics.activeCalls());
            return Flux.just(textResponse("chunk-1"), textResponse("chunk-2"));
        });

        PriorityGuardedModel guarded = new PriorityGuardedModel(successDelegate, limiter, 2000L, true, metrics);

        List<ChatResponse> responses = guarded.stream(List.of(userMsg("hi")), List.of(), null)
                .collectList()
                .block();
        assertNotNull(responses);
        assertEquals(2, responses.size());
        assertEquals(2, limiter.availablePermits());
        assertEquals(0, metrics.activeCalls());

        // Cancel mid-stream must still release permit
        List<ChatResponse> cancelled = guarded.stream(List.of(userMsg("hi")), List.of(), null)
                .take(1)
                .collectList()
                .block();
        assertEquals(1, cancelled.size());
        assertEquals(2, limiter.availablePermits());
        assertEquals(0, metrics.activeCalls());

        // Error stream must also release permit
        Model errorDelegate = new StubModel(
                "gemini-3.5-flash-lite", (msgs, tools, opts) -> Flux.error(new IllegalStateException("upstream boom")));
        PriorityGuardedModel failingModel = new PriorityGuardedModel(errorDelegate, limiter, 2000L, true, metrics);
        assertThrows(IllegalStateException.class, () -> failingModel.stream(List.of(userMsg("hi")), List.of(), null)
                .collectList()
                .block());
        assertEquals(2, limiter.availablePermits());
        assertEquals(0, metrics.activeCalls());

        Gauge activeGauge =
                meterRegistry.find(LlmMetricsRecorder.METRIC_ACTIVE_CALLS).gauge();
        Gauge permitsGauge =
                meterRegistry.find(LlmMetricsRecorder.METRIC_AVAILABLE_PERMITS).gauge();
        Counter successCounter = meterRegistry
                .find(LlmMetricsRecorder.METRIC_TOTAL_CALLS)
                .tag("outcome", "success")
                .counter();
        Counter cancelledCounter = meterRegistry
                .find(LlmMetricsRecorder.METRIC_TOTAL_CALLS)
                .tag("outcome", "cancelled")
                .counter();
        Counter errorCounter = meterRegistry
                .find(LlmMetricsRecorder.METRIC_TOTAL_CALLS)
                .tag("outcome", "error")
                .counter();
        Timer successTimer = meterRegistry
                .find(LlmMetricsRecorder.METRIC_CALL_DURATION)
                .tag("outcome", "success")
                .timer();

        assertNotNull(activeGauge);
        assertNotNull(permitsGauge);
        assertEquals(0.0, activeGauge.value());
        assertEquals(2.0, permitsGauge.value());
        assertNotNull(successCounter);
        assertEquals(1.0, successCounter.count());
        assertNotNull(cancelledCounter);
        assertEquals(1.0, cancelledCounter.count());
        assertNotNull(errorCounter);
        assertEquals(1.0, errorCounter.count());
        assertNotNull(successTimer);
        assertEquals(1L, successTimer.count());
    }

    @Test
    void stripsReasoningEffortFromGenerateOptionsBeforeCallingDelegate() {
        PriorityLlmLimiter limiter = new PriorityLlmLimiter(1);
        AtomicReference<GenerateOptions> captured = new AtomicReference<>();
        Model delegate = new StubModel("gemini-3.5-flash-lite", (msgs, tools, opts) -> {
            captured.set(opts);
            return Flux.just(textResponse("ok"));
        });

        PriorityGuardedModel guarded =
                new PriorityGuardedModel(delegate, limiter, 2000L, true, LlmMetricsRecorder.noop(limiter));

        GenerateOptions incoming = GenerateOptions.builder()
                .temperature(0.3)
                .maxTokens(256)
                .reasoningEffort("high")
                .additionalBodyParams(Map.of(
                        "reasoning_effort",
                        "medium",
                        "extra",
                        Map.of("reasoning_effort", "low", "safeKey", "safeValue"),
                        "top_level_safe",
                        42))
                .build();

        guarded.stream(List.of(userMsg("test")), List.of(), incoming)
                .collectList()
                .block();

        GenerateOptions forwarded = captured.get();
        assertNotNull(forwarded);
        assertNull(forwarded.getReasoningEffort());
        assertEquals(0.3, forwarded.getTemperature());
        assertEquals(256, forwarded.getMaxTokens());
        assertEquals(42, forwarded.getAdditionalBodyParams().get("top_level_safe"));
        assertNull(forwarded.getAdditionalBodyParams().get("reasoning_effort"));
        @SuppressWarnings("unchecked")
        Map<String, Object> nested =
                (Map<String, Object>) forwarded.getAdditionalBodyParams().get("extra");
        assertEquals("safeValue", nested.get("safeKey"));
        assertNull(nested.get("reasoning_effort"));
    }

    @Test
    void defersBackgroundCallsWhenForegroundHoldsPermit() {
        PriorityLlmLimiter limiter = new PriorityLlmLimiter(1);
        SimpleMeterRegistry meterRegistry = new SimpleMeterRegistry();
        LlmMetricsRecorder metrics = new LlmMetricsRecorder(limiter, meterRegistry);
        Model delegate = new StubModel("gemini-3.5-flash-lite", (msgs, tools, opts) -> Flux.just(textResponse("ok")));
        PriorityGuardedModel guarded = new PriorityGuardedModel(delegate, limiter, 80L, true, metrics);

        try (PriorityLlmLimiter.Permit held = limiter.acquire(PriorityLlmLimiter.Priority.FOREGROUND, 500L)) {
            WakerException ex =
                    assertThrows(WakerException.class, () -> guarded.stream(List.of(userMsg("bg")), List.of(), null)
                            .contextWrite(LlmPriorityContext.reactorContext(PriorityLlmLimiter.Priority.BACKGROUND))
                            .collectList()
                            .block());
            assertEquals("LLM_BACKGROUND_DEFERRED", ex.code());
        }

        Counter rejected = meterRegistry
                .find(LlmMetricsRecorder.METRIC_TOTAL_CALLS)
                .tag("priority", "background")
                .tag("outcome", "rejected")
                .counter();
        assertNotNull(rejected);
        assertEquals(1.0, rejected.count());
        assertTrue(limiter.availablePermits() == 1);
    }

    @Test
    void doesNotFallbackAfterVisibleContentIsEmittedOrOnNonRetryableErrors() {
        PriorityLlmLimiter limiter = new PriorityLlmLimiter(2);
        List<String> invokedModels = new ArrayList<>();
        Model partialFailureDelegate = new StubModel("primary-model", (msgs, tools, opts) -> {
            invokedModels.add(opts != null && opts.getModelName() != null ? opts.getModelName() : "primary-model");
            return Flux.concat(
                    Flux.just(textResponse("partial answer")),
                    Flux.error(OpenAIException.create(503, "ServiceUnavailableError", "503", null)));
        });

        PriorityGuardedModel guardedPartial = new PriorityGuardedModel(
                partialFailureDelegate,
                limiter,
                2000L,
                true,
                LlmMetricsRecorder.noop(limiter),
                List.of("fallback-model"));

        assertThrows(OpenAIException.class, () -> guardedPartial.stream(List.of(userMsg("hi")), List.of(), null)
                .collectList()
                .block());
        assertEquals(List.of("primary-model"), invokedModels);
        assertEquals(2, limiter.availablePermits());

        // Non-retryable 401 should not trigger fallback
        invokedModels.clear();
        Model authFailDelegate = new StubModel("primary-model", (msgs, tools, opts) -> {
            invokedModels.add(opts != null && opts.getModelName() != null ? opts.getModelName() : "primary-model");
            return Flux.error(OpenAIException.create(401, "Invalid API key", "invalid_api_key", null));
        });
        PriorityGuardedModel guardedAuthFail = new PriorityGuardedModel(
                authFailDelegate, limiter, 2000L, true, LlmMetricsRecorder.noop(limiter), List.of("fallback-model"));

        assertThrows(OpenAIException.class, () -> guardedAuthFail.stream(List.of(userMsg("hi")), List.of(), null)
                .collectList()
                .block());
        assertEquals(List.of("primary-model"), invokedModels);
        assertEquals(2, limiter.availablePermits());
    }

    @Test
    void skipsEmptyChunkAndMissingFallbackModelWhilePreservingPrimaryErrorWhenAllFallbacksFail() {
        PriorityLlmLimiter limiter = new PriorityLlmLimiter(2);
        List<String> invokedModels = new ArrayList<>();
        SimpleMeterRegistry meterRegistry = new SimpleMeterRegistry();
        LlmMetricsRecorder metrics = new LlmMetricsRecorder(limiter, meterRegistry);

        Model delegate = new StubModel("primary-model", (msgs, tools, opts) -> {
            String modelName = opts != null && opts.getModelName() != null ? opts.getModelName() : "primary-model";
            invokedModels.add(modelName);
            if ("primary-model".equals(modelName)) {
                return Flux.concat(
                        Flux.just(textResponse("")),
                        Flux.error(OpenAIException.create(
                                400,
                                "OpenAI API error in streaming response: litellm.ServiceUnavailableError: UNAVAILABLE",
                                "unknown_error",
                                null)));
            }
            if ("missing-fallback".equals(modelName)) {
                return Flux.error(OpenAIException.create(404, "Model does not exist", "model_not_found", null));
            }
            return Flux.just(textResponse("ok from backup-2"));
        });

        PriorityGuardedModel guarded = new PriorityGuardedModel(
                delegate, limiter, 2000L, true, metrics, List.of("missing-fallback", "backup-2"));

        List<ChatResponse> responses = guarded.stream(List.of(userMsg("hi")), List.of(), null)
                .collectList()
                .block();
        assertNotNull(responses);
        assertEquals(List.of("primary-model", "missing-fallback", "backup-2"), invokedModels);
        assertEquals(2, limiter.availablePermits());
        assertEquals(0, metrics.activeCalls());
        Counter backupSuccess = meterRegistry
                .find(LlmMetricsRecorder.METRIC_TOTAL_CALLS)
                .tag("model", "backup-2")
                .tag("outcome", "success")
                .counter();
        assertNotNull(backupSuccess);
        assertEquals(1.0, backupSuccess.count());

        // If every configured fallback is 404, surface the original transient error from primary
        PriorityGuardedModel allMissingFallback = new PriorityGuardedModel(
                delegate, limiter, 2000L, true, LlmMetricsRecorder.noop(limiter), List.of("missing-fallback"));
        OpenAIException ex = assertThrows(
                OpenAIException.class, () -> allMissingFallback.stream(List.of(userMsg("hi")), List.of(), null)
                        .collectList()
                        .block());
        assertTrue(ex.getMessage().contains("ServiceUnavailableError"));
        assertEquals(2, limiter.availablePermits());
    }

    private static Msg userMsg(String text) {
        return Msg.builder().role(MsgRole.USER).textContent(text).build();
    }

    private static ChatResponse textResponse(String text) {
        return ChatResponse.builder()
                .content(List.of(TextBlock.builder().text(text).build()))
                .finishReason("stop")
                .build();
    }

    @FunctionalInterface
    private interface StreamHandler {
        Flux<ChatResponse> handle(List<Msg> messages, List<ToolSchema> tools, GenerateOptions options);
    }

    private static final class StubModel implements Model {
        private final String modelName;
        private final StreamHandler handler;

        private StubModel(String modelName, StreamHandler handler) {
            this.modelName = modelName;
            this.handler = handler;
        }

        @Override
        public Flux<ChatResponse> stream(List<Msg> messages, List<ToolSchema> tools, GenerateOptions options) {
            return handler.handle(messages, tools, options);
        }

        @Override
        public String getModelName() {
            return modelName;
        }
    }
}
