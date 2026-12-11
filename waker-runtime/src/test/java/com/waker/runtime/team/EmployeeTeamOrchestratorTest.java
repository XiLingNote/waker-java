package com.waker.runtime.team;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.waker.common.error.ErrorCode;
import com.waker.common.error.WakerException;
import com.waker.common.limiter.PriorityLlmLimiter;
import com.waker.runtime.agent.DigitalEmployeeAgentFactory;
import com.waker.runtime.config.WakerRuntimeProperties;
import com.waker.runtime.employee.DigitalEmployeeProfile;
import com.waker.runtime.employee.InMemoryDigitalEmployeeRegistry;
import com.waker.runtime.llm.LlmMetricsRecorder;
import com.waker.runtime.llm.LlmPriorityContext;
import com.waker.runtime.llm.PriorityGuardedModel;
import com.waker.runtime.llm.WakerLlmModelFactory;
import com.waker.runtime.studio.AgentScopeStudioLifecycle;
import io.agentscope.core.message.Msg;
import io.agentscope.core.message.MsgRole;
import io.agentscope.core.message.TextBlock;
import io.agentscope.core.model.ChatResponse;
import io.agentscope.core.model.GenerateOptions;
import io.agentscope.core.model.Model;
import io.agentscope.core.model.ToolSchema;
import io.agentscope.core.state.InMemoryAgentStateStore;
import java.nio.file.Path;
import java.util.List;
import java.util.Set;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.stream.Collectors;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import reactor.core.publisher.Flux;

class EmployeeTeamOrchestratorTest {

    @TempDir
    Path tempDir;

    @Test
    void executesParallelDagLayersWithExplicitHandoffsIsolatedReviewSessionsAndReworkLoop() throws Exception {
        InMemoryDigitalEmployeeRegistry registry = new InMemoryDigitalEmployeeRegistry();
        registry.save(DigitalEmployeeProfile.builder()
                .employeeId("qa-reviewer")
                .name("QA Reviewer")
                .role("Independent Quality & Security Auditor")
                .skills(List.of("audit", "review", "compliance"))
                .systemPrompt("Verify evidence, accuracy, and compliance rigorously.")
                .enabled(true)
                .build());

        PriorityLlmLimiter limiter = new PriorityLlmLimiter(4);
        CountDownLatch parallelLayerLatch = new CountDownLatch(2);
        AtomicInteger opsAttempt = new AtomicInteger();
        CopyOnWriteArrayList<List<Msg>> reviewerSeenHistories = new CopyOnWriteArrayList<>();
        CopyOnWriteArrayList<PriorityLlmLimiter.Priority> observedPriorities = new CopyOnWriteArrayList<>();
        CopyOnWriteArrayList<GenerateOptions> observedOptions = new CopyOnWriteArrayList<>();

        WakerLlmModelFactory modelFactory = modelName -> new PriorityGuardedModel(
                new Model() {
                    @Override
                    public Flux<ChatResponse> stream(
                            List<Msg> messages, List<ToolSchema> tools, GenerateOptions options) {
                        return Flux.deferContextual(ctxView -> {
                            observedPriorities.add(LlmPriorityContext.resolve(ctxView));
                            if (options != null) {
                                observedOptions.add(options);
                            }
                            String sys = messages.stream()
                                    .filter(m -> m.getRole() == MsgRole.SYSTEM)
                                    .map(Msg::getTextContent)
                                    .findFirst()
                                    .orElse("");
                            String lastUser = messages.stream()
                                    .filter(m -> m.getRole() == MsgRole.USER)
                                    .reduce((a, b) -> b)
                                    .map(Msg::getTextContent)
                                    .orElse("");

                            // Peer Review path
                            if (lastUser.contains("Independent Peer Reviewer")) {
                                reviewerSeenHistories.add(List.copyOf(messages));
                                if (lastUser.contains("Initial draft latency report")) {
                                    return Flux.just(ChatResponse.builder()
                                            .content(List.of(TextBlock.builder()
                                                    .text(
                                                            """
                                                            <think>checking p99 values</think>
                                                            ```json
                                                            {"verdict":"CHANGES_REQUESTED","score":62,"issues":["Missing P99 metric"],"comment":"Please include P99 latency numbers."}
                                                            ```
                                                            """)
                                                    .build()))
                                            .finishReason("stop")
                                            .build());
                                }
                                return Flux.just(ChatResponse.builder()
                                        .content(List.of(TextBlock.builder()
                                                .text(
                                                        "{\"verdict\":\"APPROVED\",\"score\":95,\"issues\":[],\"comment\":\"Evidence complete and verified.\"}")
                                                .build()))
                                        .finishReason("stop")
                                        .build());
                            }

                            // Parallel layer 1 barrier to prove true concurrency on virtual threads
                            if (sys.contains("ops-oncall") || sys.contains("research-analyst")) {
                                parallelLayerLatch.countDown();
                                try {
                                    parallelLayerLatch.await(3, TimeUnit.SECONDS);
                                } catch (InterruptedException ex) {
                                    Thread.currentThread().interrupt();
                                }
                            }

                            if (sys.contains("ops-oncall")) {
                                int attempt = opsAttempt.incrementAndGet();
                                String text = attempt == 1
                                        ? "Initial draft latency report [INTERNAL_SCRATCHPAD_SECRET_TOKEN]"
                                        : "Final latency report: P99=142ms, errorRate=0.02%";
                                return Flux.just(ChatResponse.builder()
                                        .content(List.of(
                                                TextBlock.builder().text(text).build()))
                                        .finishReason("stop")
                                        .build());
                            }

                            if (sys.contains("research-analyst")) {
                                return Flux.just(ChatResponse.builder()
                                        .content(List.of(TextBlock.builder()
                                                .text("Benchmark summary: target P99 <= 150ms")
                                                .build()))
                                        .finishReason("stop")
                                        .build());
                            }

                            // Downstream synthesis task receives upstream handoff artifacts
                            return Flux.just(ChatResponse.builder()
                                    .content(List.of(TextBlock.builder()
                                            .text("Synthesis Plan based on: " + lastUser)
                                            .build()))
                                    .finishReason("stop")
                                    .build());
                        });
                    }

                    @Override
                    public String getModelName() {
                        return "team-test-model";
                    }
                },
                limiter,
                5000L,
                true,
                LlmMetricsRecorder.noop(limiter));

        WakerRuntimeProperties properties = new WakerRuntimeProperties(tempDir.toString(), "team-test-model", 4);

        try (DigitalEmployeeAgentFactory factory = new DigitalEmployeeAgentFactory(
                        registry,
                        modelFactory,
                        properties,
                        new InMemoryAgentStateStore(),
                        new AgentScopeStudioLifecycle(properties.studio()));
                EmployeeTeamOrchestrator orchestrator =
                        new EmployeeTeamOrchestrator(registry, factory, new IndependentReviewerSelector(registry))) {

            TeamTaskPlan plan = new TeamTaskPlan(
                    "team-it-1",
                    "ses-team-1",
                    "u-lead",
                    "Q4 Latency Optimization",
                    "Audit production latency and draft optimization plan",
                    "general-assistant",
                    List.of(
                            new TeamSubtaskSpec(
                                    "sub-metrics",
                                    "Collect prod latency metrics",
                                    "Gather P99 latency and error rates",
                                    "ops-oncall",
                                    "qa-reviewer",
                                    List.of(),
                                    List.of("Must contain P99 number"),
                                    true),
                            new TeamSubtaskSpec(
                                    "sub-bench",
                                    "Analyze industry benchmarks",
                                    "Identify target P99 SLA",
                                    "research-analyst",
                                    "qa-reviewer",
                                    List.of(),
                                    List.of("Include SLA threshold"),
                                    true),
                            new TeamSubtaskSpec(
                                    "sub-plan",
                                    "Synthesize optimization plan",
                                    "Combine metrics and benchmarks into action plan",
                                    "general-assistant",
                                    null,
                                    List.of("sub-metrics", "sub-bench"),
                                    List.of("Reference both upstream artifacts"),
                                    true)),
                    3,
                    PriorityLlmLimiter.Priority.BACKGROUND);

            TeamExecutionResult result = orchestrator.executePlan(plan);

            assertEquals(TeamTaskStatus.COMPLETED, result.status());
            assertEquals(3, result.subtasks().size());
            assertTrue(result.subtasks().stream().allMatch(s -> s.status() == TeamSubtaskStatus.COMPLETED));
            assertEquals(0L, parallelLayerLatch.getCount(), "Layer 1 subtasks must execute concurrently");

            // Check ops-oncall went through CHANGES_REQUESTED -> rework -> APPROVED
            TeamSubtaskResult metricsSub = result.subtasks().get(0);
            assertEquals("ops-oncall", metricsSub.assigneeEmployeeId());
            assertEquals("qa-reviewer", metricsSub.reviewerEmployeeId());
            assertEquals(2, metricsSub.reviewRounds());
            assertEquals(
                    PeerReviewVerdict.CHANGES_REQUESTED,
                    metricsSub.reviewHistory().get(0).verdict());
            assertEquals(
                    PeerReviewVerdict.APPROVED,
                    metricsSub.reviewHistory().get(1).verdict());
            assertNotEquals(
                    metricsSub.reviewHistory().get(0).reviewSessionId(),
                    metricsSub.reviewHistory().get(1).reviewSessionId(),
                    "Each peer review round must run in a brand-new isolated reviewSessionId");
            assertNotEquals(
                    metricsSub.subSessionId(), metricsSub.reviewHistory().get(0).reviewSessionId());
            assertTrue(metricsSub.outputSummary().contains("P99=142ms"));

            // Check auto-selected reviewer for general-assistant is never general-assistant
            TeamSubtaskResult planSub = result.subtasks().get(2);
            assertNotNull(planSub.reviewerEmployeeId());
            assertNotEquals("general-assistant", planSub.reviewerEmployeeId());
            assertTrue(planSub.outputSummary().contains("P99=142ms"));
            assertTrue(planSub.outputSummary().contains("target P99 <= 150ms"));

            // Verify review session isolation: reviewer never sees assignee's multi-turn internal history
            assertFalse(reviewerSeenHistories.isEmpty());
            for (List<Msg> revMsgs : reviewerSeenHistories) {
                long userMsgCount = revMsgs.stream()
                        .filter(m -> m.getRole() == MsgRole.USER)
                        .count();
                assertEquals(1L, userMsgCount, "Isolated reviewSessionId must contain only the single review prompt");
            }

            // Verify explicit handoffs cover all 4 lifecycle types
            Set<TeamHandoffType> handoffTypes = result.handoffs().stream()
                    .map(TeamHandoffRecord::handoffType)
                    .collect(Collectors.toSet());
            assertTrue(handoffTypes.contains(TeamHandoffType.DELEGATE));
            assertTrue(handoffTypes.contains(TeamHandoffType.HANDOFF));
            assertTrue(handoffTypes.contains(TeamHandoffType.REVIEW_REQUEST));
            assertTrue(handoffTypes.contains(TeamHandoffType.REVIEW_FEEDBACK));

            // Verify priority propagation and reasoning_effort absence
            assertFalse(observedPriorities.isEmpty());
            assertTrue(observedPriorities.stream().allMatch(p -> p == PriorityLlmLimiter.Priority.BACKGROUND));
            assertTrue(observedOptions.stream().allMatch(o -> o.getReasoningEffort() == null));
        }
    }

    @Test
    void enforcesAntiSelfReviewConstraintDagValidationAndMaxReviewRounds() {
        InMemoryDigitalEmployeeRegistry registry = new InMemoryDigitalEmployeeRegistry();
        IndependentReviewerSelector selector = new IndependentReviewerSelector(registry);

        // 1. Explicit self-review must throw CONFLICT
        TeamSubtaskSpec spec = TeamSubtaskSpec.of("Audit", "Audit config", "ops-oncall", "ops-oncall");
        WakerException selfReviewEx =
                assertThrows(WakerException.class, () -> selector.selectReviewer("ops-oncall", "ops-oncall", spec));
        assertEquals(ErrorCode.CONFLICT.code(), selfReviewEx.code());

        // 2. Single enabled employee registry must refuse auto-selecting self
        InMemoryDigitalEmployeeRegistry singleRegistry = new InMemoryDigitalEmployeeRegistry(
                List.of(DigitalEmployeeProfile.builder()
                        .employeeId("solo-emp")
                        .name("Solo")
                        .enabled(true)
                        .build()),
                "solo-emp");
        IndependentReviewerSelector soloSelector = new IndependentReviewerSelector(singleRegistry);
        WakerException noReviewerEx =
                assertThrows(WakerException.class, () -> soloSelector.selectReviewer("solo-emp", null, spec));
        assertEquals(ErrorCode.CONFLICT.code(), noReviewerEx.code());

        // 3. Cycle detection & maxReviewRounds termination
        PriorityLlmLimiter limiter = new PriorityLlmLimiter(2);
        WakerLlmModelFactory alwaysChangesModel = modelName -> new PriorityGuardedModel(
                new Model() {
                    @Override
                    public Flux<ChatResponse> stream(
                            List<Msg> messages, List<ToolSchema> tools, GenerateOptions options) {
                        String lastUser = messages.stream()
                                .filter(m -> m.getRole() == MsgRole.USER)
                                .reduce((a, b) -> b)
                                .map(Msg::getTextContent)
                                .orElse("");
                        String reply = lastUser.contains("Independent Peer Reviewer")
                                ? "{\"verdict\":\"CHANGES_REQUESTED\",\"score\":50,\"issues\":[\"Incomplete\"],\"comment\":\"Still missing detail\"}"
                                : "Draft output";
                        return Flux.just(ChatResponse.builder()
                                .content(List.of(TextBlock.builder().text(reply).build()))
                                .finishReason("stop")
                                .build());
                    }

                    @Override
                    public String getModelName() {
                        return "loop-model";
                    }
                },
                limiter,
                5000L,
                true,
                LlmMetricsRecorder.noop(limiter));

        WakerRuntimeProperties properties =
                new WakerRuntimeProperties(tempDir.resolve("ws-loop").toString(), "loop-model", 2);

        try (DigitalEmployeeAgentFactory factory = new DigitalEmployeeAgentFactory(
                        registry,
                        alwaysChangesModel,
                        properties,
                        new InMemoryAgentStateStore(),
                        new AgentScopeStudioLifecycle(properties.studio()));
                EmployeeTeamOrchestrator orchestrator = new EmployeeTeamOrchestrator(registry, factory, selector)) {

            // Self-review in plan fails fast
            TeamTaskPlan selfPlan = new TeamTaskPlan(
                    null,
                    null,
                    "u-1",
                    "Self Review Plan",
                    "Test self review",
                    "general-assistant",
                    List.of(TeamSubtaskSpec.of("Task A", "Do A", "ops-oncall", "ops-oncall")),
                    2,
                    PriorityLlmLimiter.Priority.FOREGROUND);
            WakerException planSelfEx = assertThrows(WakerException.class, () -> orchestrator.executePlan(selfPlan));
            assertEquals(ErrorCode.CONFLICT.code(), planSelfEx.code());

            // Cycle detection fails fast with INVALID_ARGUMENT
            TeamTaskPlan cyclePlan = new TeamTaskPlan(
                    null,
                    null,
                    "u-1",
                    "Cycle Plan",
                    "Test cycle",
                    "general-assistant",
                    List.of(
                            new TeamSubtaskSpec(
                                    "s1",
                                    "S1",
                                    "Desc 1",
                                    "ops-oncall",
                                    "research-analyst",
                                    List.of("s2"),
                                    List.of(),
                                    true),
                            new TeamSubtaskSpec(
                                    "s2",
                                    "S2",
                                    "Desc 2",
                                    "research-analyst",
                                    "ops-oncall",
                                    List.of("s1"),
                                    List.of(),
                                    true)),
                    2,
                    PriorityLlmLimiter.Priority.FOREGROUND);
            WakerException cycleEx = assertThrows(WakerException.class, () -> orchestrator.executePlan(cyclePlan));
            assertEquals(ErrorCode.INVALID_ARGUMENT.code(), cycleEx.code());

            // Max review rounds stops cleanly and marks task FAILED
            TeamTaskPlan maxRoundsPlan = new TeamTaskPlan(
                    "team-max-rounds",
                    null,
                    "u-1",
                    "Max Rounds Test",
                    "Ensure bounded review iterations",
                    "general-assistant",
                    List.of(TeamSubtaskSpec.of("Task B", "Do B", "ops-oncall", "research-analyst")),
                    2,
                    PriorityLlmLimiter.Priority.FOREGROUND);
            TeamExecutionResult maxRoundsResult = orchestrator.executePlan(maxRoundsPlan);
            assertEquals(TeamTaskStatus.FAILED, maxRoundsResult.status());
            TeamSubtaskResult sub = maxRoundsResult.subtasks().get(0);
            assertEquals(TeamSubtaskStatus.FAILED, sub.status());
            assertEquals(2, sub.reviewRounds());
            assertEquals(2, sub.reviewHistory().size());
        }
    }
}
