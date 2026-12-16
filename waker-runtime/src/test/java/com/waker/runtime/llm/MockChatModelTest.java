package com.waker.runtime.llm;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.waker.common.json.JsonUtils;
import com.waker.common.limiter.PriorityLlmLimiter;
import com.waker.runtime.config.WakerRuntimeProperties;
import io.agentscope.core.message.Msg;
import io.agentscope.core.message.MsgRole;
import io.agentscope.core.model.ChatResponse;
import io.agentscope.core.model.Model;
import io.agentscope.core.model.transport.HttpTransport;
import io.agentscope.core.model.transport.HttpTransportException;
import java.util.List;
import org.junit.jupiter.api.Test;

class MockChatModelTest {

    @Test
    void streamsMultiChunkDialogueAndBriefingsWithoutExternalNetwork() {
        WakerRuntimeProperties.LlmProperties mockLlmProps = new WakerRuntimeProperties.LlmProperties(
                "https://api.openai.com/v1", "", null, true, 5000L, true, 8, 2, 100L, 500L, List.of(), true, true);
        WakerRuntimeProperties props = new WakerRuntimeProperties(
                ".waker/test-mock", "gpt-4o-mini", 2, mockLlmProps, WakerRuntimeProperties.StudioProperties.defaults());

        HttpTransport failingTransport = new HttpTransport() {
            @Override
            public io.agentscope.core.model.transport.HttpResponse execute(
                    io.agentscope.core.model.transport.HttpRequest request) {
                throw new HttpTransportException("External HTTP must not be called in mock mode");
            }

            @Override
            public reactor.core.publisher.Flux<String> stream(io.agentscope.core.model.transport.HttpRequest request) {
                return reactor.core.publisher.Flux.error(
                        new HttpTransportException("External HTTP stream must not be called in mock mode"));
            }

            @Override
            public void close() {}
        };

        PriorityLlmLimiter limiter = new PriorityLlmLimiter(2);
        DefaultWakerLlmModelFactory factory =
                new DefaultWakerLlmModelFactory(props, limiter, failingTransport, LlmMetricsRecorder.noop(limiter));

        Model model = factory.createModel(null);

        // 1. Standard dialogue returns multi-chunk demo guidance
        List<ChatResponse> chatChunks = model.stream(
                        List.of(Msg.builder()
                                .role(MsgRole.USER)
                                .textContent("你好，帮我总结今天的值守能力")
                                .build()),
                        List.of(),
                        null)
                .collectList()
                .block();
        assertNotNull(chatChunks);
        assertEquals(2, chatChunks.size());
        String combinedChat = chatChunks.stream()
                .flatMap(c -> c.getContent().stream())
                .map(Object::toString)
                .reduce("", String::concat);
        assertTrue(combinedChat.contains("Mock LLM"));
        assertEquals(2, limiter.availablePermits());

        // 2. Relevance classifier prompt returns valid trigger JSON
        List<ChatResponse> scoreChunks = model.stream(
                        List.of(
                                Msg.builder()
                                        .role(MsgRole.SYSTEM)
                                        .textContent("You are Waker's proactive signal relevance classifier.")
                                        .build(),
                                Msg.builder()
                                        .role(MsgRole.USER)
                                        .textContent("Signal: Critical release v0.1.0 published")
                                        .build()),
                        List.of(),
                        null)
                .collectList()
                .block();
        assertNotNull(scoreChunks);
        assertEquals(1, scoreChunks.size());
        String jsonText = ((io.agentscope.core.message.TextBlock)
                        scoreChunks.get(0).getContent().get(0))
                .getText();
        var root = JsonUtils.readTree(jsonText);
        assertEquals("trigger", root.get("decision").asText());
        assertTrue(root.get("score").asDouble() >= 0.65);

        // 3. Briefing prompt returns Markdown digest
        List<ChatResponse> digestChunks = model.stream(
                        List.of(Msg.builder()
                                .role(MsgRole.USER)
                                .textContent(
                                        "Signal: Release v0.1.0\nPlease produce a concise, actionable Markdown briefing.")
                                .build()),
                        List.of(),
                        null)
                .collectList()
                .block();
        assertNotNull(digestChunks);
        String digestText = ((io.agentscope.core.message.TextBlock)
                        digestChunks.get(0).getContent().get(0))
                .getText();
        assertFalse(digestText.isBlank());
        assertTrue(digestText.contains("###"));
    }
}
