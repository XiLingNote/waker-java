package com.waker.runtime.state;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.waker.common.limiter.PriorityLlmLimiter;
import com.waker.runtime.agent.DigitalEmployeeAgentFactory;
import com.waker.runtime.config.WakerRuntimeProperties;
import com.waker.runtime.employee.InMemoryDigitalEmployeeRegistry;
import com.waker.runtime.llm.LlmMetricsRecorder;
import com.waker.runtime.llm.PriorityGuardedModel;
import com.waker.runtime.llm.WakerLlmModelFactory;
import com.waker.runtime.studio.AgentScopeStudioLifecycle;
import io.agentscope.core.agent.RuntimeContext;
import io.agentscope.core.message.Msg;
import io.agentscope.core.message.MsgRole;
import io.agentscope.core.message.TextBlock;
import io.agentscope.core.model.ChatResponse;
import io.agentscope.core.model.GenerateOptions;
import io.agentscope.core.model.Model;
import io.agentscope.core.model.ToolSchema;
import io.agentscope.harness.agent.HarnessAgent;
import java.nio.file.Path;
import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.stream.Collectors;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import reactor.core.publisher.Flux;

/**
 * End-to-end restart recovery test proving that a {@link HarnessAgent} backed by {@link RedisAgentStateStore}
 * resumes full multi-turn conversation context by {@code sessionId} after the previous runtime instance is destroyed.
 */
class RedisStateStoreRestartRecoveryTest {

    @TempDir
    Path tempDir;

    @Test
    void restoresConversationContextAcrossFactoryRestartAndIsolatesDifferentSessions() {
        // Shared simulated Redis backend outliving individual JVM / factory instances
        InMemoryRedisStateClient sharedRedisBackend = new InMemoryRedisStateClient();
        CopyOnWriteArrayList<List<Msg>> capturedModelInputs = new CopyOnWriteArrayList<>();

        WakerRuntimeProperties properties = new WakerRuntimeProperties(
                tempDir.toString(),
                "test-model",
                2,
                WakerRuntimeProperties.LlmProperties.defaults(),
                WakerRuntimeProperties.StudioProperties.defaults(),
                new WakerRuntimeProperties.StateStoreProperties("redis", "waker:test:state", 3600L, ".waker/state"));

        // Instance 1: run Turn 1 on sess-resume-1, then close factory1 to simulate process restart
        RedisAgentStateStore storeInstance1 = new RedisAgentStateStore(sharedRedisBackend, 3600L);
        try (DigitalEmployeeAgentFactory factory1 = createFactory(properties, storeInstance1, capturedModelInputs)) {
            HarnessAgent agent1 = factory1.getOrCreateAgent("research-analyst");
            RuntimeContext resumeCtx =
                    RuntimeContext.builder().sessionId("sess-resume-1").build();

            Msg reply1 = agent1.call("Remember launch codename APOLLO-42.", resumeCtx)
                    .block();
            assertNotNull(reply1);
            assertTrue(reply1.getTextContent().contains("userTurns=1"), "Turn 1 reply: " + reply1.getTextContent());
            assertTrue(storeInstance1.exists(null, "sess-resume-1"));
        }

        // Instance 2: brand new RedisAgentStateStore & DigitalEmployeeAgentFactory connected to the same Redis backend
        RedisAgentStateStore storeInstance2 = new RedisAgentStateStore(sharedRedisBackend, 3600L);
        try (DigitalEmployeeAgentFactory factory2 = createFactory(properties, storeInstance2, capturedModelInputs)) {
            HarnessAgent agent2 = factory2.getOrCreateAgent("research-analyst");
            RuntimeContext resumedCtx =
                    RuntimeContext.builder().sessionId("sess-resume-1").build();

            Msg reply2 =
                    agent2.call("What was the launch codename?", resumedCtx).block();
            assertNotNull(reply2);
            assertTrue(
                    reply2.getTextContent().contains("userTurns=2"),
                    "Expected restored 2 user turns after restart, got: " + reply2.getTextContent());

            // Verify model actually received Turn 1 user message in recovered history
            List<Msg> turn2Input = capturedModelInputs.get(1);
            String allHistoryText = turn2Input.stream().map(Msg::getTextContent).collect(Collectors.joining("\n"));
            assertTrue(
                    allHistoryText.contains("APOLLO-42"),
                    "Expected Turn 1 message restored in model input:\n" + allHistoryText);

            // Different sessionId on the same restarted instance must be completely isolated
            RuntimeContext otherCtx =
                    RuntimeContext.builder().sessionId("sess-isolated-2").build();
            Msg isolatedReply = agent2.call("Fresh conversation.", otherCtx).block();
            assertNotNull(isolatedReply);
            assertTrue(
                    isolatedReply.getTextContent().contains("userTurns=1"),
                    "Isolated session must start at turn 1, got: " + isolatedReply.getTextContent());
            List<Msg> isolatedInput = capturedModelInputs.get(2);
            assertFalse(
                    isolatedInput.stream().anyMatch(m -> m.getTextContent().contains("APOLLO-42")),
                    "Isolated session must not leak context from sess-resume-1");
        }

        // Deleting session resets continuity cleanly
        storeInstance2.delete(null, "sess-resume-1");
        assertFalse(storeInstance2.exists(null, "sess-resume-1"));

        RedisAgentStateStore storeInstance3 = new RedisAgentStateStore(sharedRedisBackend, 3600L);
        try (DigitalEmployeeAgentFactory factory3 = createFactory(properties, storeInstance3, capturedModelInputs)) {
            HarnessAgent agent3 = factory3.getOrCreateAgent("research-analyst");
            Msg resetReply = agent3.call(
                            "New start after delete.",
                            RuntimeContext.builder().sessionId("sess-resume-1").build())
                    .block();
            assertNotNull(resetReply);
            assertEquals(4, capturedModelInputs.size());
            assertTrue(resetReply.getTextContent().contains("userTurns=1"));
        }
    }

    private DigitalEmployeeAgentFactory createFactory(
            WakerRuntimeProperties properties,
            RedisAgentStateStore stateStore,
            CopyOnWriteArrayList<List<Msg>> capturedModelInputs) {
        PriorityLlmLimiter limiter = new PriorityLlmLimiter(2);
        WakerLlmModelFactory modelFactory = modelName -> {
            Model delegate = new Model() {
                @Override
                public Flux<ChatResponse> stream(List<Msg> messages, List<ToolSchema> tools, GenerateOptions options) {
                    capturedModelInputs.add(List.copyOf(messages));
                    long userTurns = messages.stream()
                            .filter(m -> m.getRole() == MsgRole.USER)
                            .count();
                    String lastUser = messages.stream()
                            .filter(m -> m.getRole() == MsgRole.USER)
                            .reduce((a, b) -> b)
                            .map(Msg::getTextContent)
                            .orElse("");
                    return Flux.just(ChatResponse.builder()
                            .content(List.of(TextBlock.builder()
                                    .text("ack|userTurns=" + userTurns + "|last=" + lastUser)
                                    .build()))
                            .finishReason("stop")
                            .build());
                }

                @Override
                public String getModelName() {
                    return "test-model";
                }
            };
            return new PriorityGuardedModel(delegate, limiter, 2000L, true, LlmMetricsRecorder.noop(limiter));
        };
        return new DigitalEmployeeAgentFactory(
                new InMemoryDigitalEmployeeRegistry(),
                modelFactory,
                properties,
                stateStore,
                new AgentScopeStudioLifecycle(properties.studio()));
    }
}
