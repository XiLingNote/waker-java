package com.waker.runtime.agent;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNotSame;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.waker.common.error.WakerException;
import com.waker.common.limiter.PriorityLlmLimiter;
import com.waker.runtime.config.WakerRuntimeProperties;
import com.waker.runtime.employee.DigitalEmployeeProfile;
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
import io.agentscope.core.state.InMemoryAgentStateStore;
import io.agentscope.harness.agent.HarnessAgent;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import reactor.core.publisher.Flux;

class DigitalEmployeeAgentFactoryTest {

    @TempDir
    Path tempDir;

    @Test
    void buildsIsolatedHarnessAgentsAndPreservesPerSessionMemory() {
        InMemoryDigitalEmployeeRegistry registry = new InMemoryDigitalEmployeeRegistry();
        PriorityLlmLimiter limiter = new PriorityLlmLimiter(2);
        CopyOnWriteArrayList<List<Msg>> seenHistories = new CopyOnWriteArrayList<>();

        WakerLlmModelFactory modelFactory = modelName -> {
            String resolved = (modelName == null || modelName.isBlank()) ? "test-default-model" : modelName;
            Model stub = new Model() {
                @Override
                public Flux<ChatResponse> stream(List<Msg> messages, List<ToolSchema> tools, GenerateOptions options) {
                    seenHistories.add(List.copyOf(messages));
                    long userTurns = messages.stream()
                            .filter(m -> m.getRole() == MsgRole.USER)
                            .count();
                    String reply = "model=" + resolved + "|turns=" + userTurns + "|last="
                            + messages.get(messages.size() - 1).getTextContent();
                    return Flux.just(ChatResponse.builder()
                            .content(List.of(TextBlock.builder().text(reply).build()))
                            .finishReason("stop")
                            .build());
                }

                @Override
                public String getModelName() {
                    return resolved;
                }
            };
            return new PriorityGuardedModel(stub, limiter, 2000L, true, LlmMetricsRecorder.noop(limiter));
        };

        WakerRuntimeProperties properties = new WakerRuntimeProperties(
                tempDir.toString(),
                "test-default-model",
                2,
                WakerRuntimeProperties.LlmProperties.defaults(),
                WakerRuntimeProperties.StudioProperties.defaults());

        InMemoryAgentStateStore stateStore = new InMemoryAgentStateStore();
        AgentScopeStudioLifecycle studioLifecycle = new AgentScopeStudioLifecycle(properties.studio());

        try (DigitalEmployeeAgentFactory factory =
                new DigitalEmployeeAgentFactory(registry, modelFactory, properties, stateStore, studioLifecycle)) {
            HarnessAgent analyst = factory.getOrCreateAgent("research-analyst");
            assertNotNull(analyst.getAgentId());
            assertEquals("Research Analyst", analyst.getName());
            assertEquals("Technology & Market Research Specialist", analyst.getDescription());
            assertEquals("test-default-model", analyst.getModel().getModelName());
            assertTrue(Files.isDirectory(tempDir.resolve("employees").resolve("research-analyst")));
            assertTrue(
                    analyst.getToolkit().getToolNames().stream()
                            .noneMatch(t -> t.toLowerCase().contains("shell")),
                    "Shell tool must stay disabled by default when not in allowedTools");

            // Cached reuse for identical profile
            assertSame(analyst, factory.getOrCreateAgent("research-analyst"));

            RuntimeContext sessionA =
                    RuntimeContext.builder().sessionId("sess-a").build();
            RuntimeContext sessionB =
                    RuntimeContext.builder().sessionId("sess-b").build();

            Msg turn1 = analyst.call("first question", sessionA).block();
            assertNotNull(turn1);
            assertTrue(turn1.getTextContent().contains("turns=1"));

            Msg turn2 = analyst.call("follow-up question", sessionA).block();
            assertNotNull(turn2);
            assertTrue(turn2.getTextContent().contains("turns=2"));

            // Independent session should start clean
            Msg otherSessionTurn = analyst.call("isolated question", sessionB).block();
            assertNotNull(otherSessionTurn);
            assertTrue(otherSessionTurn.getTextContent().contains("turns=1"));

            // System prompt includes persona details
            assertTrue(seenHistories.get(0).stream()
                    .anyMatch(m ->
                            m.getRole() == MsgRole.SYSTEM && m.getTextContent().contains("Research Analyst")));

            // Updating profile invalidates and rebuilds cached HarnessAgent
            DigitalEmployeeProfile updated = registry.findById("research-analyst").orElseThrow().toBuilder()
                    .model("custom-pro-model")
                    .build();
            registry.save(updated);

            HarnessAgent rebuilt = factory.getOrCreateAgent("research-analyst");
            assertNotSame(analyst, rebuilt);
            assertEquals("custom-pro-model", rebuilt.getModel().getModelName());
        }
    }

    @Test
    void rejectsDisabledUnknownAndPathTraversalProfiles() {
        InMemoryDigitalEmployeeRegistry registry = new InMemoryDigitalEmployeeRegistry();
        registry.save(DigitalEmployeeProfile.builder()
                .employeeId("disabled-bot")
                .name("Disabled Bot")
                .enabled(false)
                .build());
        registry.save(DigitalEmployeeProfile.builder()
                .employeeId("escaping-bot")
                .name("Escaping Bot")
                .workspaceDir("../../etc")
                .enabled(true)
                .build());

        WakerRuntimeProperties properties = new WakerRuntimeProperties(tempDir.toString(), "test-model", 2);
        WakerLlmModelFactory unusedModelFactory = modelName -> new Model() {
            @Override
            public Flux<ChatResponse> stream(List<Msg> messages, List<ToolSchema> tools, GenerateOptions options) {
                return Flux.empty();
            }

            @Override
            public String getModelName() {
                return "test-model";
            }
        };

        try (DigitalEmployeeAgentFactory factory = new DigitalEmployeeAgentFactory(
                registry,
                unusedModelFactory,
                properties,
                new InMemoryAgentStateStore(),
                new AgentScopeStudioLifecycle(properties.studio()))) {
            WakerException missing = assertThrows(WakerException.class, () -> factory.createAgent("non-existent"));
            assertEquals("EMPLOYEE_NOT_FOUND", missing.code());

            WakerException disabled = assertThrows(WakerException.class, () -> factory.createAgent("disabled-bot"));
            assertEquals("EMPLOYEE_DISABLED", disabled.code());

            WakerException traversal = assertThrows(WakerException.class, () -> factory.createAgent("escaping-bot"));
            assertEquals("WORKSPACE_PATH_TRAVERSAL", traversal.code());
        }
    }
}
