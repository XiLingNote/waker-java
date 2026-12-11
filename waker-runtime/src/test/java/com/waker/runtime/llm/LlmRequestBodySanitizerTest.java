package com.waker.runtime.llm;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.agentscope.core.model.transport.HttpRequest;
import io.agentscope.core.model.transport.HttpResponse;
import io.agentscope.core.model.transport.HttpTransport;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.jupiter.api.Test;
import reactor.core.publisher.Flux;

class LlmRequestBodySanitizerTest {

    @Test
    void stripsTopLevelAndNestedReasoningEffortFields() {
        LlmRequestBodySanitizer sanitizer = new LlmRequestBodySanitizer(true);
        String payload =
                """
                {
                  "model": "gemini-3.5-flash-lite",
                  "reasoning_effort": "high",
                  "temperature": 0.2,
                  "extra_body": {
                    "reasoning_effort": "medium",
                    "keep": true
                  },
                  "messages": [
                    {"role": "user", "content": "hello", "reasoning_effort": "low"}
                  ]
                }
                """;

        String sanitized = sanitizer.sanitize(payload);

        assertFalse(sanitized.contains("reasoning_effort"));
        assertTrue(sanitized.contains("gemini-3.5-flash-lite"));
        assertTrue(sanitized.contains("\"keep\":true"));
        assertTrue(sanitized.contains("\"content\":\"hello\""));
    }

    @Test
    void leavesPayloadUnchangedWhenDisabledOrNotJson() {
        LlmRequestBodySanitizer disabled = new LlmRequestBodySanitizer(false);
        String payload = "{\"model\":\"m\",\"reasoning_effort\":\"high\"}";
        assertEquals(payload, disabled.sanitize(payload));

        LlmRequestBodySanitizer enabled = new LlmRequestBodySanitizer(true);
        String invalidJson = "not-json-with-reasoning_effort";
        assertEquals(invalidJson, enabled.sanitize(invalidJson));

        byte[] cleanBytes = "{\"model\":\"m\"}".getBytes(StandardCharsets.UTF_8);
        assertArrayEquals(cleanBytes, enabled.sanitize(cleanBytes));
    }

    @Test
    void sanitizesByteArrayPayload() {
        LlmRequestBodySanitizer sanitizer = new LlmRequestBodySanitizer(true);
        byte[] raw = "{\"model\":\"m\",\"reasoning_effort\":\"low\"}".getBytes(StandardCharsets.UTF_8);

        byte[] sanitized = sanitizer.sanitize(raw);
        String text = new String(sanitized, StandardCharsets.UTF_8);

        assertFalse(text.contains("reasoning_effort"));
        assertTrue(text.contains("\"model\":\"m\""));
    }

    @Test
    void sanitizingHttpTransportStripsFieldForExecuteAndStream() {
        AtomicReference<HttpRequest> capturedExecute = new AtomicReference<>();
        AtomicReference<HttpRequest> capturedStream = new AtomicReference<>();
        AtomicBoolean closed = new AtomicBoolean(false);

        HttpTransport delegate = new HttpTransport() {
            @Override
            public HttpResponse execute(HttpRequest request) {
                capturedExecute.set(request);
                return HttpResponse.builder().statusCode(200).body("{}").build();
            }

            @Override
            public Flux<String> stream(HttpRequest request) {
                capturedStream.set(request);
                return Flux.just("chunk-1", "chunk-2");
            }

            @Override
            public void close() {
                closed.set(true);
            }
        };

        SanitizingHttpTransport transport = new SanitizingHttpTransport(delegate, new LlmRequestBodySanitizer(true));

        HttpRequest request = HttpRequest.builder()
                .url("http://127.0.0.1:4000/v1/chat/completions")
                .method("POST")
                .headers(Map.of("Authorization", "Bearer dummy", "Content-Type", "application/json"))
                .body("{\"model\":\"test\",\"reasoning_effort\":\"high\",\"stream\":true}")
                .build();

        HttpResponse response = transport.execute(request);
        assertEquals(200, response.getStatusCode());
        assertFalse(capturedExecute.get().getBody().contains("reasoning_effort"));
        assertEquals("Bearer dummy", capturedExecute.get().getHeaders().get("Authorization"));

        List<String> chunks = transport.stream(request).collectList().block();
        assertEquals(List.of("chunk-1", "chunk-2"), chunks);
        assertFalse(capturedStream.get().getBody().contains("reasoning_effort"));
        assertEquals(request.getUrl(), capturedStream.get().getUrl());

        transport.close();
        assertTrue(closed.get());
    }
}
