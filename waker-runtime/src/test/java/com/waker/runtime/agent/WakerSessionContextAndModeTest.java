package com.waker.runtime.agent;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.waker.common.limiter.PriorityLlmLimiter;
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
import io.agentscope.core.model.ChatUsage;
import io.agentscope.core.model.GenerateOptions;
import io.agentscope.core.model.Model;
import io.agentscope.core.model.ToolSchema;
import io.agentscope.core.state.InMemoryAgentStateStore;
import io.agentscope.harness.agent.HarnessAgent;
import java.nio.file.Path;
import java.util.List;
import java.util.Optional;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import reactor.core.publisher.Flux;

class WakerSessionContextAndModeTest {

    @TempDir
    Path tempDir;

    @Test
    void buildsDistinctExecutionTierInstructionsForAllFourModes() {
        String flash = WakerSessionContextHook.buildExecutionModePrompt("flash", "minimal")
                .orElseThrow();
        assertTrue(flash.contains("<execution_mode mode=\"flash\">"));
        assertTrue(flash.contains("直接高效"));
        assertTrue(flash.contains("minimal"));

        String thinking = WakerSessionContextHook.buildExecutionModePrompt("thinking", "low")
                .orElseThrow();
        assertTrue(thinking.contains("<execution_mode mode=\"thinking\">"));
        assertTrue(thinking.contains("深度思考"));
        assertTrue(thinking.contains("low"));

        String pro = WakerSessionContextHook.buildExecutionModePrompt("pro", "medium")
                .orElseThrow();
        assertTrue(pro.contains("<execution_mode mode=\"pro\">"));
        assertTrue(pro.contains("分步执行计划"));
        assertTrue(pro.contains("medium"));

        String ultra = WakerSessionContextHook.buildExecutionModePrompt("ultra", "high")
                .orElseThrow();
        assertTrue(ultra.contains("<execution_mode mode=\"ultra\">"));
        assertTrue(ultra.contains("交叉验证"));
        assertTrue(ultra.contains("high"));

        assertTrue(WakerSessionContextHook.buildExecutionModePrompt(null, null).isEmpty());
        assertTrue(WakerSessionContextHook.buildExecutionModePrompt("invalid", "unknown")
                .isEmpty());
    }

    @Test
    void propagatesModePromptAndPerTurnModelOverrideWithoutLeakingReasoningEffortToLlmOptions() {
        InMemoryDigitalEmployeeRegistry registry = new InMemoryDigitalEmployeeRegistry();
        PriorityLlmLimiter limiter = new PriorityLlmLimiter(4);
        CopyOnWriteArrayList<String> capturedSystemPrompts = new CopyOnWriteArrayList<>();
        CopyOnWriteArrayList<GenerateOptions> capturedOptions = new CopyOnWriteArrayList<>();

        WakerLlmModelFactory modelFactory = modelName -> {
            String baseModel = (modelName == null || modelName.isBlank()) ? "default-base-model" : modelName;
            Model delegate = new Model() {
                @Override
                public Flux<ChatResponse> stream(List<Msg> messages, List<ToolSchema> tools, GenerateOptions options) {
                    String sys = messages.stream()
                            .filter(m -> m.getRole() == MsgRole.SYSTEM)
                            .map(Msg::getTextContent)
                            .reduce((a, b) -> a + "\n" + b)
                            .orElse("");
                    capturedSystemPrompts.add(sys);
                    capturedOptions.add(options);
                    return Flux.just(ChatResponse.builder()
                            .content(List.of(TextBlock.builder().text("tier-ok").build()))
                            .finishReason("stop")
                            .build());
                }

                @Override
                public String getModelName() {
                    return baseModel;
                }
            };
            return new PriorityGuardedModel(delegate, limiter, 2000L, true, LlmMetricsRecorder.noop(limiter));
        };

        WakerRuntimeProperties properties = new WakerRuntimeProperties(tempDir.toString(), "default-base-model", 4);

        try (DigitalEmployeeAgentFactory factory = new DigitalEmployeeAgentFactory(
                registry,
                modelFactory,
                properties,
                new InMemoryAgentStateStore(),
                new AgentScopeStudioLifecycle(properties.studio()))) {
            HarnessAgent agent = factory.getOrCreateAgent("research-analyst");

            RuntimeContext ctx = RuntimeContext.builder()
                    .sessionId("sess-tier-1")
                    .userId("u-1")
                    .put(WakerSessionContextHook.CTX_KEY_MODE, "ultra")
                    .put(WakerSessionContextHook.CTX_KEY_MODEL_NAME, "gemini-4-hydrogen")
                    .put(WakerSessionContextHook.CTX_KEY_REASONING_EFFORT, "high")
                    .build();

            Msg reply = agent.call("Analyze multi-region architecture", ctx).block();
            assertNotNull(reply);
            assertEquals("tier-ok", reply.getTextContent());

            assertFalse(capturedSystemPrompts.isEmpty());
            String sys = capturedSystemPrompts.get(0);
            assertTrue(sys.contains("<execution_mode mode=\"ultra\">"), "Missing ultra mode block: " + sys);
            assertTrue(sys.contains("high"), "Missing local reasoning effort guidance: " + sys);

            assertFalse(capturedOptions.isEmpty());
            GenerateOptions effectiveOptions = capturedOptions.get(0);
            assertNotNull(effectiveOptions);
            assertEquals("gemini-4-hydrogen", effectiveOptions.getModelName());
            assertNull(
                    effectiveOptions.getReasoningEffort(),
                    "reasoning_effort must NEVER be passed to outbound LLM options");
            if (effectiveOptions.getAdditionalBodyParams() != null) {
                assertFalse(effectiveOptions.getAdditionalBodyParams().containsKey("reasoning_effort"));
            }
        }
    }

    @Test
    void injectsActiveThreadGoalAcrossTurnsAndStopsAfterCleared() {
        InMemoryDigitalEmployeeRegistry registry = new InMemoryDigitalEmployeeRegistry();
        PriorityLlmLimiter limiter = new PriorityLlmLimiter(4);
        CopyOnWriteArrayList<String> capturedSystemPrompts = new CopyOnWriteArrayList<>();
        AtomicReference<String> activeGoalRef = new AtomicReference<>("完成 Q4 竞品功能矩阵，并附带引用来源与可执行建议");

        WakerLlmModelFactory modelFactory = modelName -> {
            Model delegate = new Model() {
                @Override
                public Flux<ChatResponse> stream(List<Msg> messages, List<ToolSchema> tools, GenerateOptions options) {
                    String sys = messages.stream()
                            .filter(m -> m.getRole() == MsgRole.SYSTEM)
                            .map(Msg::getTextContent)
                            .reduce((a, b) -> a + "\n" + b)
                            .orElse("");
                    capturedSystemPrompts.add(sys);
                    return Flux.just(ChatResponse.builder()
                            .content(List.of(
                                    TextBlock.builder().text("goal-turn-ok").build()))
                            .finishReason("stop")
                            .build());
                }

                @Override
                public String getModelName() {
                    return "goal-test-model";
                }
            };
            return new PriorityGuardedModel(delegate, limiter, 2000L, true, LlmMetricsRecorder.noop(limiter));
        };

        WakerRuntimeProperties properties = new WakerRuntimeProperties(tempDir.toString(), "goal-test-model", 4);
        ThreadGoalProvider goalProvider =
                (threadId, userId) -> Optional.ofNullable(activeGoalRef.get()).filter(s -> !s.isBlank());

        try (DigitalEmployeeAgentFactory factory = new DigitalEmployeeAgentFactory(
                registry,
                modelFactory,
                properties,
                new InMemoryAgentStateStore(),
                new AgentScopeStudioLifecycle(properties.studio()),
                null,
                null,
                null,
                null,
                null,
                null,
                null,
                goalProvider)) {
            HarnessAgent agent = factory.getOrCreateAgent("research-analyst");

            RuntimeContext ctx = RuntimeContext.builder()
                    .sessionId("sess-goal-1")
                    .userId("u-goal")
                    .build();

            agent.call("第一步：梳理竞品列表", ctx).block();
            agent.call("第二步：补充定价对比", ctx).block();

            assertEquals(2, capturedSystemPrompts.size());
            assertTrue(capturedSystemPrompts.get(0).contains("<thread_goal>"));
            assertTrue(capturedSystemPrompts.get(0).contains("完成 Q4 竞品功能矩阵"));
            assertTrue(capturedSystemPrompts.get(1).contains("<thread_goal>"));
            assertTrue(capturedSystemPrompts.get(1).contains("完成 Q4 竞品功能矩阵"));

            // Clear goal and confirm third turn no longer injects <thread_goal>
            activeGoalRef.set(null);
            agent.call("第三步：闲聊总结", ctx).block();
            assertEquals(3, capturedSystemPrompts.size());
            assertFalse(capturedSystemPrompts.get(2).contains("<thread_goal>"));
        }
    }

    @Test
    void recordsProviderTokenUsageAndFallsBackToCharacterEstimationWhenUsageMissing() {
        InMemoryDigitalEmployeeRegistry registry = new InMemoryDigitalEmployeeRegistry();
        PriorityLlmLimiter limiter = new PriorityLlmLimiter(4);
        CopyOnWriteArrayList<RunRecorder.RecordedRun> recordedRuns = new CopyOnWriteArrayList<>();
        AtomicReference<Boolean> emitProviderUsage = new AtomicReference<>(true);

        WakerLlmModelFactory modelFactory = modelName -> {
            Model delegate = new Model() {
                @Override
                public Flux<ChatResponse> stream(List<Msg> messages, List<ToolSchema> tools, GenerateOptions options) {
                    if (Boolean.TRUE.equals(emitProviderUsage.get())) {
                        return Flux.just(ChatResponse.builder()
                                .content(List.of(TextBlock.builder()
                                        .text("provider-reported-ok")
                                        .build()))
                                .usage(new ChatUsage(320, 80, 100, 0.25))
                                .finishReason("stop")
                                .build());
                    }
                    return Flux.just(ChatResponse.builder()
                            .content(List.of(TextBlock.builder()
                                    .text("这是一段不返回 provider usage 的估算测试回复内容。")
                                    .build()))
                            .finishReason("stop")
                            .build());
                }

                @Override
                public String getModelName() {
                    return "gemini-3.5-flash-lite";
                }
            };
            return new PriorityGuardedModel(delegate, limiter, 2000L, true, LlmMetricsRecorder.noop(limiter));
        };

        WakerRuntimeProperties properties = new WakerRuntimeProperties(tempDir.toString(), "gemini-3.5-flash-lite", 4);

        try (DigitalEmployeeAgentFactory factory = new DigitalEmployeeAgentFactory(
                registry,
                modelFactory,
                properties,
                new InMemoryAgentStateStore(),
                new AgentScopeStudioLifecycle(properties.studio()),
                null,
                null,
                null,
                null,
                null,
                null,
                null,
                null,
                recordedRuns::add)) {
            HarnessAgent agent = factory.getOrCreateAgent("general-assistant");

            // Turn 1: provider reports explicit ChatUsage -> estimated=false
            RuntimeContext ctx1 = RuntimeContext.builder()
                    .sessionId("sess-usage-1")
                    .userId("u-usage")
                    .put(WakerSessionContextHook.CTX_KEY_RUN_ID, "run-provider-1")
                    .build();
            agent.call("Summarize quarterly revenue", ctx1).block();

            // Turn 2: provider omits ChatUsage -> estimated=true with non-zero counts
            emitProviderUsage.set(false);
            RuntimeContext ctx2 = RuntimeContext.builder()
                    .sessionId("sess-usage-1")
                    .userId("u-usage")
                    .put(WakerSessionContextHook.CTX_KEY_RUN_ID, "run-estimated-2")
                    .build();
            agent.call("请对比两份架构方案的延迟差异", ctx2).block();

            assertEquals(2, recordedRuns.size());

            RunRecorder.RecordedRun first = recordedRuns.get(0);
            assertEquals("run-provider-1", first.runId());
            assertEquals("sess-usage-1", first.threadId());
            assertEquals("u-usage", first.userId());
            assertEquals("completed", first.status());
            assertEquals("gemini-3.5-flash-lite", first.modelName());
            assertEquals(320L, first.inputTokens());
            assertEquals(80L, first.outputTokens());
            assertEquals(100L, first.cachedTokens());
            assertEquals(400L, first.totalTokens());
            assertFalse(first.estimated());

            RunRecorder.RecordedRun second = recordedRuns.get(1);
            assertEquals("run-estimated-2", second.runId());
            assertEquals("completed", second.status());
            assertTrue(second.estimated());
            assertTrue(second.inputTokens() > 0L);
            assertTrue(second.outputTokens() > 0L);
            assertEquals(second.inputTokens() + second.outputTokens(), second.totalTokens());
        }
    }
}
