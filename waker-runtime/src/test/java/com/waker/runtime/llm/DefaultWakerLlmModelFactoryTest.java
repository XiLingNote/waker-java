package com.waker.runtime.llm;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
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
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import java.util.List;
import java.util.Map;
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
}
