package com.waker.runtime.llm;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.waker.common.limiter.PriorityLlmLimiter;
import com.waker.runtime.config.WakerRuntimeProperties;
import io.agentscope.core.message.Msg;
import io.agentscope.core.message.MsgRole;
import io.agentscope.core.message.TextBlock;
import io.agentscope.core.model.ChatResponse;
import io.agentscope.core.model.GenerateOptions;
import io.agentscope.core.model.Model;
import io.agentscope.core.model.transport.HttpRequest;
import io.agentscope.core.model.transport.HttpResponse;
import io.agentscope.core.model.transport.HttpTransport;
import io.agentscope.extensions.model.openai.exception.OpenAIException;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.jupiter.api.Test;
import reactor.core.publisher.Flux;

class DefaultWakerLlmModelFactoryTest {

    @Test
    void openAiModelStreamsThroughSanitizingTransportAndStripsReasoningEffort() {
        AtomicReference<HttpRequest> outboundRequest = new AtomicReference<>();
        HttpTransport stubTransport = new HttpTransport() {
            @Override
            public HttpResponse execute(HttpRequest request) {
                outboundRequest.set(request);
                return HttpResponse.builder().statusCode(200).body("{}").build();
            }

            @Override
            public Flux<String> stream(HttpRequest request) {
                outboundRequest.set(request);
                String chunk1 =
                        """
                        {"id":"chatcmpl-1","object":"chat.completion.chunk","created":1700000000,\
                        "model":"gemini-3.5-flash-lite","choices":[{"index":0,"delta":{"role":"assistant",\
                        "content":"hello from litellm"},"finish_reason":null}]}""";
                String chunk2 =
                        """
                        {"id":"chatcmpl-1","object":"chat.completion.chunk","created":1700000000,\
                        "model":"gemini-3.5-flash-lite","choices":[{"index":0,"delta":{},"finish_reason":"stop"}]}""";
                return Flux.just(chunk1, chunk2);
            }

            @Override
            public void close() {
                // no-op stub transport
            }
        };

        WakerRuntimeProperties properties = new WakerRuntimeProperties(
                ".waker/test",
                "gemini-3.5-flash-lite",
                2,
                new WakerRuntimeProperties.LlmProperties(
                        "http://127.0.0.1:4000/v1", "dummy-test-key", null, true, 5000L, true, 8),
                WakerRuntimeProperties.StudioProperties.defaults());

        PriorityLlmLimiter limiter = new PriorityLlmLimiter(2);
        SimpleMeterRegistry meterRegistry = new SimpleMeterRegistry();
        LlmMetricsRecorder metrics = new LlmMetricsRecorder(limiter, meterRegistry);
        SanitizingHttpTransport sanitizingTransport =
                new SanitizingHttpTransport(stubTransport, new LlmRequestBodySanitizer(true));

        DefaultWakerLlmModelFactory factory =
                new DefaultWakerLlmModelFactory(properties, limiter, sanitizingTransport, metrics);

        Model model = factory.createModel(null);
        assertEquals("gemini-3.5-flash-lite", model.getModelName());

        GenerateOptions optionsWithForbiddenField = GenerateOptions.builder()
                .reasoningEffort("high")
                .temperature(0.1)
                .additionalBodyParams(Map.of("reasoning_effort", "medium", "user", "waker-test"))
                .build();

        List<ChatResponse> responses = model.stream(
                        List.of(Msg.builder()
                                .role(MsgRole.USER)
                                .textContent("ping")
                                .build()),
                        List.of(),
                        optionsWithForbiddenField)
                .collectList()
                .block();

        assertNotNull(responses);
        assertFalse(responses.isEmpty());
        String combinedText = responses.stream()
                .flatMap(r -> r.getContent().stream())
                .filter(TextBlock.class::isInstance)
                .map(b -> ((TextBlock) b).getText())
                .reduce("", String::concat);
        assertTrue(combinedText.contains("hello from litellm"), "Unexpected text: " + combinedText);

        HttpRequest sent = outboundRequest.get();
        assertNotNull(sent);
        assertEquals("http://127.0.0.1:4000/v1/chat/completions", sent.getUrl());
        assertEquals("Bearer dummy-test-key", sent.getHeaders().get("Authorization"));
        assertFalse(sent.getBody().contains("reasoning_effort"), "Forbidden field leaked: " + sent.getBody());
        assertTrue(sent.getBody().contains("gemini-3.5-flash-lite"));
        assertEquals(2, limiter.availablePermits());
    }

    @Test
    void retriesStreamingLiteLlmVertexUnavailableErrorEvenWhenCodeIsNull() {
        AtomicInteger attempts = new AtomicInteger(0);
        String streamUnavailableFrame =
                """
                {"error":{"message":"litellm.ServiceUnavailableError: Vertex_ai_betaException - UNAVAILABLE - \
                This model is currently experiencing high demand. Spikes in demand are usually temporary. \
                Please try again later.","type":"service_unavailable","code":null}}""";

        HttpTransport flakyTransport = new HttpTransport() {
            @Override
            public HttpResponse execute(HttpRequest request) {
                return HttpResponse.builder().statusCode(200).body("{}").build();
            }

            @Override
            public Flux<String> stream(HttpRequest request) {
                int current = attempts.incrementAndGet();
                if (current <= 2) {
                    return Flux.just(streamUnavailableFrame);
                }
                String okChunk =
                        """
                        {"id":"chatcmpl-retry","object":"chat.completion.chunk","created":1700000000,\
                        "model":"gemini-3.5-flash-lite","choices":[{"index":0,"delta":{"role":"assistant",\
                        "content":"recovered after retry"},"finish_reason":"stop"}]}""";
                return Flux.just(okChunk);
            }

            @Override
            public void close() {}
        };

        WakerRuntimeProperties properties = new WakerRuntimeProperties(
                ".waker/test",
                "gemini-3.5-flash-lite",
                2,
                new WakerRuntimeProperties.LlmProperties(
                        "http://127.0.0.1:4000/v1",
                        "dummy-test-key",
                        null,
                        true,
                        5000L,
                        true,
                        8,
                        4,
                        10L,
                        40L,
                        List.of()),
                WakerRuntimeProperties.StudioProperties.defaults());

        PriorityLlmLimiter limiter = new PriorityLlmLimiter(2);
        DefaultWakerLlmModelFactory factory = new DefaultWakerLlmModelFactory(
                properties,
                limiter,
                new SanitizingHttpTransport(flakyTransport, new LlmRequestBodySanitizer(true)),
                LlmMetricsRecorder.noop(limiter));

        Model model = factory.createModel(null);
        List<ChatResponse> responses = model.stream(
                        List.of(Msg.builder()
                                .role(MsgRole.USER)
                                .textContent("ping")
                                .build()),
                        List.of(),
                        null)
                .collectList()
                .block();

        assertNotNull(responses);
        assertEquals(3, attempts.get());
        String text = responses.stream()
                .flatMap(r -> r.getContent().stream())
                .filter(TextBlock.class::isInstance)
                .map(b -> ((TextBlock) b).getText())
                .reduce("", String::concat);
        assertTrue(text.contains("recovered after retry"), "Unexpected text: " + text);
        assertEquals(2, limiter.availablePermits());
    }

    @Test
    void fallsBackToSecondaryModelAfterPrimaryRetriesExhaustedAndUnwrapsRootCauseWhenAllFail() {
        List<String> requestedBodies = new ArrayList<>();
        String streamUnavailableFrame =
                """
                {"error":{"message":"litellm.ServiceUnavailableError: Vertex_ai_betaException - UNAVAILABLE - \
                This model is currently experiencing high demand.","type":"service_unavailable","code":null}}""";

        HttpTransport fallbackTransport = new HttpTransport() {
            @Override
            public HttpResponse execute(HttpRequest request) {
                return HttpResponse.builder().statusCode(200).body("{}").build();
            }

            @Override
            public Flux<String> stream(HttpRequest request) {
                requestedBodies.add(request.getBody());
                if (request.getBody().contains("\"gemini-3.5-flash-lite\"")) {
                    return Flux.just(streamUnavailableFrame);
                }
                String okChunk =
                        """
                        {"id":"chatcmpl-fb","object":"chat.completion.chunk","created":1700000000,\
                        "model":"gemini-3.1-flash-lite","choices":[{"index":0,"delta":{"role":"assistant",\
                        "content":"served by fallback"},"finish_reason":"stop"}]}""";
                return Flux.just(okChunk);
            }

            @Override
            public void close() {}
        };

        WakerRuntimeProperties properties = new WakerRuntimeProperties(
                ".waker/test",
                "gemini-3.5-flash-lite",
                2,
                new WakerRuntimeProperties.LlmProperties(
                        "http://127.0.0.1:4000/v1",
                        "dummy-test-key",
                        null,
                        true,
                        5000L,
                        true,
                        8,
                        2,
                        10L,
                        20L,
                        List.of("gemini-3.1-flash-lite")),
                WakerRuntimeProperties.StudioProperties.defaults());

        PriorityLlmLimiter limiter = new PriorityLlmLimiter(2);
        DefaultWakerLlmModelFactory factory = new DefaultWakerLlmModelFactory(
                properties,
                limiter,
                new SanitizingHttpTransport(fallbackTransport, new LlmRequestBodySanitizer(true)),
                LlmMetricsRecorder.noop(limiter));

        List<ChatResponse> responses = factory.createModel(null).stream(
                        List.of(Msg.builder()
                                .role(MsgRole.USER)
                                .textContent("ping")
                                .build()),
                        List.of(),
                        null)
                .collectList()
                .block();

        assertNotNull(responses);
        assertEquals(3, requestedBodies.size(), "Expected 2 attempts on primary + 1 on fallback");
        assertTrue(requestedBodies.get(0).contains("\"gemini-3.5-flash-lite\""));
        assertTrue(requestedBodies.get(1).contains("\"gemini-3.5-flash-lite\""));
        assertTrue(requestedBodies.get(2).contains("\"gemini-3.1-flash-lite\""));
        String text = responses.stream()
                .flatMap(r -> r.getContent().stream())
                .filter(TextBlock.class::isInstance)
                .map(b -> ((TextBlock) b).getText())
                .reduce("", String::concat);
        assertTrue(text.contains("served by fallback"));
        assertEquals(2, limiter.availablePermits());

        // When no fallback succeeds, surface the underlying OpenAIException rather than RetryExhaustedException
        HttpTransport alwaysUnavailableTransport = new HttpTransport() {
            @Override
            public HttpResponse execute(HttpRequest request) {
                return HttpResponse.builder().statusCode(503).body("{}").build();
            }

            @Override
            public Flux<String> stream(HttpRequest request) {
                return Flux.just(streamUnavailableFrame);
            }

            @Override
            public void close() {}
        };
        WakerRuntimeProperties noFallbackProps = new WakerRuntimeProperties(
                ".waker/test",
                "gemini-3.5-flash-lite",
                2,
                new WakerRuntimeProperties.LlmProperties(
                        "http://127.0.0.1:4000/v1",
                        "dummy-test-key",
                        null,
                        true,
                        5000L,
                        true,
                        8,
                        2,
                        10L,
                        20L,
                        List.of()),
                WakerRuntimeProperties.StudioProperties.defaults());
        DefaultWakerLlmModelFactory failingFactory = new DefaultWakerLlmModelFactory(
                noFallbackProps,
                limiter,
                new SanitizingHttpTransport(alwaysUnavailableTransport, new LlmRequestBodySanitizer(true)),
                LlmMetricsRecorder.noop(limiter));

        OpenAIException surfaced = assertThrows(OpenAIException.class, () -> failingFactory.createModel(null).stream(
                        List.of(Msg.builder()
                                .role(MsgRole.USER)
                                .textContent("ping")
                                .build()),
                        List.of(),
                        null)
                .collectList()
                .block());
        assertTrue(surfaced.getMessage().contains("ServiceUnavailableError"));
        assertEquals(2, limiter.availablePermits());
    }
}
