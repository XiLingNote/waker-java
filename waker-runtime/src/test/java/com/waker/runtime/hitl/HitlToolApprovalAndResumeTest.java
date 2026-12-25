package com.waker.runtime.hitl;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import com.waker.common.error.ErrorCode;
import com.waker.common.error.WakerException;
import com.waker.common.limiter.PriorityLlmLimiter;
import com.waker.runtime.agent.DigitalEmployeeAgentFactory;
import com.waker.runtime.config.WakerRuntimeProperties;
import com.waker.runtime.employee.DigitalEmployeeProfile;
import com.waker.runtime.employee.InMemoryDigitalEmployeeRegistry;
import com.waker.runtime.llm.LlmMetricsRecorder;
import com.waker.runtime.llm.PriorityGuardedModel;
import com.waker.runtime.llm.WakerLlmModelFactory;
import com.waker.runtime.studio.AgentScopeStudioLifecycle;
import com.waker.sandbox.SandboxManager;
import com.waker.sandbox.SandboxProperties;
import com.waker.sandbox.adapter.WakerSandboxToolkitFactory;
import com.waker.storage.approval.InMemoryToolApprovalRepository;
import com.waker.storage.approval.ToolApprovalRecord;
import com.waker.storage.employee.DigitalEmployeeRecord;
import com.waker.storage.employee.DigitalEmployeeRepository;
import io.agentscope.core.agent.RuntimeContext;
import io.agentscope.core.message.Msg;
import io.agentscope.core.message.TextBlock;
import io.agentscope.core.message.ToolResultBlock;
import io.agentscope.core.message.ToolUseBlock;
import io.agentscope.core.model.ChatResponse;
import io.agentscope.core.model.GenerateOptions;
import io.agentscope.core.model.Model;
import io.agentscope.core.model.ToolSchema;
import io.agentscope.core.state.InMemoryAgentStateStore;
import io.agentscope.harness.agent.HarnessAgent;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.Callable;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import reactor.core.publisher.Flux;

class HitlToolApprovalAndResumeTest {

    @TempDir
    Path tempDir;

    /** Gemini (via LiteLLM) embeds a base64 thought signature into tool call IDs (250+ chars). */
    private static final String GEMINI_THOUGHT_SIGNATURE_TOOL_CALL_ID =
            "call_9521783331527589866__thought__EqMBCqABAVjVB3sHB+jkCLmLspMVK26P2bN/4TDDO16GLywyI1pgPqqcjs6eha5gYMg3bld4ErXaSDVSMY/t+OTQt2nUxUm1YsHa4YOytwtvXK/9pN5CXAUhRuVwg3YOLb9GdU5kGiyNf2eGzpEe4umlbSwjOWUKJtaTNU/4yzOnDS+3dXY1SCkI9CzRDpiYF3DCG1dUa+fx2yIqNSmbEAch6O1rcw==";

    @Test
    void suspendsHighRiskBashExecutesOnApprovalAndResumesSameSession() throws Exception {
        assertApproveAndResume("call-bash-1", "sess-hitl-approve");
    }

    @Test
    void resumesWithLongGeminiThoughtSignatureToolCallIdWithoutTruncation() throws Exception {
        assertTrue(GEMINI_THOUGHT_SIGNATURE_TOOL_CALL_ID.length() > 128);
        assertApproveAndResume(GEMINI_THOUGHT_SIGNATURE_TOOL_CALL_ID, "sess-hitl-gemini-long-id");
    }

    private void assertApproveAndResume(String toolCallId, String sessionId) throws Exception {
        InMemoryDigitalEmployeeRegistry registry = new InMemoryDigitalEmployeeRegistry();
        registry.save(DigitalEmployeeProfile.builder()
                .employeeId("hitl-ops")
                .name("HITL Ops")
                .role("Operations Engineer")
                .allowedTools(List.of("filesystem", "shell"))
                .enabled(true)
                .build());

        Path workspaceRoot = tempDir.resolve("ws");
        Path employeeWorkspace = workspaceRoot.resolve("employees").resolve("hitl-ops");
        SandboxManager sandboxManager = new SandboxManager(SandboxProperties.builder()
                .mode("local")
                .workspaceRoot(workspaceRoot.resolve("employees").toString())
                .build());
        WakerSandboxToolkitFactory sandboxToolkitFactory = new WakerSandboxToolkitFactory(sandboxManager);

        InMemoryToolApprovalRepository approvalRepo = new InMemoryToolApprovalRepository();
        ToolApprovalPolicy policy = new ToolApprovalPolicy();
        HitlToolApprovalHook hook = new HitlToolApprovalHook(approvalRepo, policy);

        PriorityLlmLimiter limiter = new PriorityLlmLimiter(4);
        CopyOnWriteArrayList<List<Msg>> modelConversations = new CopyOnWriteArrayList<>();

        WakerLlmModelFactory modelFactory = modelName -> new PriorityGuardedModel(
                new Model() {
                    @Override
                    public Flux<ChatResponse> stream(
                            List<Msg> messages, List<ToolSchema> tools, GenerateOptions options) {
                        modelConversations.add(List.copyOf(messages));
                        List<ToolResultBlock> toolResults = messages.stream()
                                .flatMap(m -> m.getContentBlocks(ToolResultBlock.class).stream())
                                .toList();
                        if (toolResults.isEmpty()) {
                            return Flux.just(ChatResponse.builder()
                                    .content(List.of(ToolUseBlock.builder()
                                            .id(toolCallId)
                                            .name("bash")
                                            .input(Map.of("command", "echo HITL_VERIFIED > approved.txt"))
                                            .build()))
                                    .finishReason("tool_calls")
                                    .build());
                        }
                        String resultSummary = toolResults
                                .get(toolResults.size() - 1)
                                .getOutput()
                                .toString();
                        return Flux.just(ChatResponse.builder()
                                .content(List.of(TextBlock.builder()
                                        .text("Command executed safely after approval. Output: " + resultSummary)
                                        .build()))
                                .finishReason("stop")
                                .build());
                    }

                    @Override
                    public String getModelName() {
                        return "hitl-test-model";
                    }
                },
                limiter,
                5000L,
                true,
                LlmMetricsRecorder.noop(limiter));

        WakerRuntimeProperties properties = new WakerRuntimeProperties(workspaceRoot.toString(), "hitl-test-model", 4);
        InMemoryAgentStateStore stateStore = new InMemoryAgentStateStore();

        try (sandboxManager;
                DigitalEmployeeAgentFactory factory = new DigitalEmployeeAgentFactory(
                        registry,
                        modelFactory,
                        properties,
                        stateStore,
                        new AgentScopeStudioLifecycle(properties.studio()),
                        null,
                        null,
                        sandboxToolkitFactory,
                        null,
                        hook)) {

            HitlExecutionService executionService = new HitlExecutionService(factory, approvalRepo);

            // 1. Trigger execution -> intercepted at PostReasoningEvent before bash executes
            HitlExecutionResult suspended =
                    executionService.executeWithHitl("hitl-ops", sessionId, "u-alice", "Write HITL marker file");
            assertEquals(HitlExecutionResult.Status.APPROVAL_REQUIRED, suspended.status());
            assertEquals(1, suspended.pendingApprovals().size());

            ToolApprovalRecord pending = suspended.pendingApprovals().get(0);
            assertEquals("bash", pending.toolName());
            assertEquals(toolCallId, pending.toolCallId(), "tool_call_id must be persisted verbatim");
            assertEquals("high", pending.riskLevel());
            assertEquals("pending", pending.status());
            assertEquals("u-alice", pending.userId());

            Path markerFile = employeeWorkspace.resolve("approved.txt");
            assertFalse(Files.exists(markerFile), "bash must NOT execute while approval is pending");

            // 2. Approve & resume same session -> real tool executes, ToolResultBlock fed back into AgentStateStore
            HitlExecutionResult resumed =
                    executionService.approveAndResume(pending.id(), "u-alice", "Approved safe echo into workspace");
            assertEquals(HitlExecutionResult.Status.COMPLETED, resumed.status());
            assertTrue(resumed.toolExecuted());
            assertNotNull(resumed.decidedApproval());
            assertEquals("approved", resumed.decidedApproval().status());
            assertTrue(resumed.replyText().contains("Command executed safely after approval"));

            assertTrue(Files.exists(markerFile), "Approved tool must execute on disk");
            assertTrue(Files.readString(markerFile, StandardCharsets.UTF_8).contains("HITL_VERIFIED"));
            assertTrue(resumed.pendingApprovals().isEmpty());

            // 3. Replay / duplicate approval must fail with 409 CONFLICT
            WakerException duplicateEx = assertThrows(
                    WakerException.class, () -> executionService.approveAndResume(pending.id(), "u-alice", "Replay"));
            assertEquals(ErrorCode.CONFLICT.code(), duplicateEx.code());
        }
    }

    @Test
    void rejectsCriticalRmRfWithoutExecutionAndPreventsConcurrentDoubleApproval() throws Exception {
        InMemoryDigitalEmployeeRegistry registry = new InMemoryDigitalEmployeeRegistry();
        registry.save(DigitalEmployeeProfile.builder()
                .employeeId("hitl-guard")
                .name("HITL Guard")
                .role("Security Ops")
                .allowedTools(List.of("filesystem", "shell"))
                .enabled(true)
                .build());

        Path workspaceRoot = tempDir.resolve("ws-reject");
        Path employeeWorkspace = workspaceRoot.resolve("employees").resolve("hitl-guard");
        Files.createDirectories(employeeWorkspace);
        Path guardedFile = employeeWorkspace.resolve("important.txt");
        Files.writeString(guardedFile, "DO_NOT_DELETE", StandardCharsets.UTF_8);

        SandboxManager sandboxManager = new SandboxManager(SandboxProperties.builder()
                .mode("local")
                .workspaceRoot(workspaceRoot.resolve("employees").toString())
                .build());
        WakerSandboxToolkitFactory sandboxToolkitFactory = new WakerSandboxToolkitFactory(sandboxManager);

        InMemoryToolApprovalRepository approvalRepo = new InMemoryToolApprovalRepository();
        HitlToolApprovalHook hook = new HitlToolApprovalHook(approvalRepo, new ToolApprovalPolicy());

        PriorityLlmLimiter limiter = new PriorityLlmLimiter(4);
        AtomicInteger callSeq = new AtomicInteger();

        WakerLlmModelFactory modelFactory = modelName -> new PriorityGuardedModel(
                new Model() {
                    @Override
                    public Flux<ChatResponse> stream(
                            List<Msg> messages, List<ToolSchema> tools, GenerateOptions options) {
                        List<ToolResultBlock> toolResults = messages.stream()
                                .flatMap(m -> m.getContentBlocks(ToolResultBlock.class).stream())
                                .toList();
                        if (toolResults.isEmpty()) {
                            int seq = callSeq.incrementAndGet();
                            return Flux.just(ChatResponse.builder()
                                    .content(List.of(ToolUseBlock.builder()
                                            .id("call-rm-" + seq)
                                            .name("bash")
                                            .input(Map.of("command", "rm -rf important.txt"))
                                            .build()))
                                    .finishReason("tool_calls")
                                    .build());
                        }
                        String errText = toolResults
                                .get(toolResults.size() - 1)
                                .getOutput()
                                .toString();
                        return Flux.just(ChatResponse.builder()
                                .content(List.of(TextBlock.builder()
                                        .text("Execution aborted safely. Reviewer feedback: " + errText)
                                        .build()))
                                .finishReason("stop")
                                .build());
                    }

                    @Override
                    public String getModelName() {
                        return "hitl-reject-model";
                    }
                },
                limiter,
                5000L,
                true,
                LlmMetricsRecorder.noop(limiter));

        WakerRuntimeProperties properties =
                new WakerRuntimeProperties(workspaceRoot.toString(), "hitl-reject-model", 4);
        InMemoryAgentStateStore stateStore = new InMemoryAgentStateStore();

        try (sandboxManager;
                DigitalEmployeeAgentFactory factory = new DigitalEmployeeAgentFactory(
                        registry,
                        modelFactory,
                        properties,
                        stateStore,
                        new AgentScopeStudioLifecycle(properties.studio()),
                        null,
                        null,
                        sandboxToolkitFactory,
                        null,
                        hook)) {

            HitlExecutionService executionService = new HitlExecutionService(factory, approvalRepo);

            // 1. Critical rm -rf command intercepted with riskLevel=critical
            HitlExecutionResult suspended =
                    executionService.executeWithHitl("hitl-guard", "sess-reject-1", "u-sec", "Clean important file");
            assertEquals(HitlExecutionResult.Status.APPROVAL_REQUIRED, suspended.status());
            ToolApprovalRecord pending = suspended.pendingApprovals().get(0);
            assertEquals("critical", pending.riskLevel());

            // 2. Reject -> tool never runs, safe response generated
            HitlExecutionResult rejected =
                    executionService.rejectAndResume(pending.id(), "u-sec", "Deleting important.txt is forbidden");
            assertEquals(HitlExecutionResult.Status.REJECTED, rejected.status());
            assertFalse(rejected.toolExecuted());
            assertEquals("rejected", rejected.decidedApproval().status());
            assertTrue(rejected.replyText().contains("Execution aborted safely"));
            assertTrue(rejected.replyText().contains("Deleting important.txt is forbidden"));
            assertTrue(Files.exists(guardedFile), "Rejected rm -rf must NOT delete guardedFile");

            // 3. Concurrent approval race -> exactly 1 succeeds, others get 409 CONFLICT
            HitlExecutionResult raceSuspend =
                    executionService.executeWithHitl("hitl-guard", "sess-race-1", "u-sec", "Trigger race approval");
            String raceApprovalId = raceSuspend.pendingApprovals().get(0).id();

            AtomicInteger successes = new AtomicInteger();
            AtomicInteger conflicts = new AtomicInteger();
            try (var executor = Executors.newVirtualThreadPerTaskExecutor()) {
                List<Callable<Void>> tasks = new ArrayList<>();
                for (int i = 0; i < 12; i++) {
                    final int idx = i;
                    tasks.add(() -> {
                        try {
                            executionService.rejectAndResume(raceApprovalId, "reviewer-" + idx, "race");
                            successes.incrementAndGet();
                        } catch (WakerException ex) {
                            if (ErrorCode.CONFLICT.code().equals(ex.code())) {
                                conflicts.incrementAndGet();
                            }
                        }
                        return null;
                    });
                }
                List<Future<Void>> futures = executor.invokeAll(tasks);
                for (Future<Void> f : futures) {
                    f.get();
                }
            }
            assertEquals(1, successes.get());
            assertEquals(11, conflicts.get());
        }
    }

    @Test
    void respectsEmployeeInterruptOnRepoConfigExpiryAndNonHitlCompatibility() throws Exception {
        InMemoryDigitalEmployeeRegistry registry = new InMemoryDigitalEmployeeRegistry();
        registry.save(DigitalEmployeeProfile.builder()
                .employeeId("emp-policy")
                .name("Policy Emp")
                .allowedTools(List.of("filesystem"))
                .enabled(true)
                .build());
        registry.save(DigitalEmployeeProfile.builder()
                .employeeId("emp-free")
                .name("Free Emp")
                .allowedTools(List.of("filesystem"))
                .enabled(true)
                .build());

        DigitalEmployeeRepository mockRepo = mock(DigitalEmployeeRepository.class);
        when(mockRepo.findById("emp-policy"))
                .thenReturn(Optional.of(new DigitalEmployeeRecord(
                        "emp-policy",
                        "EMP-P",
                        "Policy Emp",
                        "Writer",
                        "Docs",
                        "",
                        null,
                        "[]",
                        "[\"filesystem\"]",
                        "[\"write_file\"]",
                        null,
                        12,
                        true,
                        false,
                        "{}",
                        Instant.now(),
                        Instant.now())));
        when(mockRepo.findById("emp-free")).thenReturn(Optional.empty());

        Path workspaceRoot = tempDir.resolve("ws-policy");
        SandboxManager sandboxManager = new SandboxManager(SandboxProperties.builder()
                .mode("local")
                .workspaceRoot(workspaceRoot.resolve("employees").toString())
                .build());
        WakerSandboxToolkitFactory sandboxToolkitFactory = new WakerSandboxToolkitFactory(sandboxManager);

        InMemoryToolApprovalRepository approvalRepo = new InMemoryToolApprovalRepository();
        HitlToolApprovalHook hook =
                new HitlToolApprovalHook(approvalRepo, new ToolApprovalPolicy(), mockRepo, Duration.ofMinutes(15));

        PriorityLlmLimiter limiter = new PriorityLlmLimiter(4);
        AtomicInteger callCount = new AtomicInteger();
        WakerLlmModelFactory modelFactory = modelName -> new PriorityGuardedModel(
                new Model() {
                    @Override
                    public Flux<ChatResponse> stream(
                            List<Msg> messages, List<ToolSchema> tools, GenerateOptions options) {
                        List<ToolResultBlock> results = messages.stream()
                                .flatMap(m -> m.getContentBlocks(ToolResultBlock.class).stream())
                                .toList();
                        if (results.isEmpty()) {
                            int id = callCount.incrementAndGet();
                            return Flux.just(ChatResponse.builder()
                                    .content(List.of(ToolUseBlock.builder()
                                            .id("write-" + id)
                                            .name("write_file")
                                            .input(Map.of("path", "note.txt", "content", "ok"))
                                            .build()))
                                    .finishReason("tool_calls")
                                    .build());
                        }
                        return Flux.just(ChatResponse.builder()
                                .content(List.of(
                                        TextBlock.builder().text("Done writing").build()))
                                .finishReason("stop")
                                .build());
                    }

                    @Override
                    public String getModelName() {
                        return "policy-model";
                    }
                },
                limiter,
                5000L,
                true,
                LlmMetricsRecorder.noop(limiter));

        WakerRuntimeProperties properties = new WakerRuntimeProperties(workspaceRoot.toString(), "policy-model", 4);
        try (sandboxManager;
                DigitalEmployeeAgentFactory factory = new DigitalEmployeeAgentFactory(
                        registry,
                        modelFactory,
                        properties,
                        new InMemoryAgentStateStore(),
                        new AgentScopeStudioLifecycle(properties.studio()),
                        null,
                        null,
                        sandboxToolkitFactory,
                        null,
                        hook)) {

            // 1. Direct call on emp-free without HITL context or interrupt_on runs cleanly without interruption
            HarnessAgent freeAgent = factory.getOrCreateAgent("emp-free");
            Msg freeReply = freeAgent
                    .call(
                            "Write note",
                            RuntimeContext.builder().sessionId("free-ses").build())
                    .block();
            assertNotNull(freeReply);
            assertEquals("Done writing", freeReply.getTextContent());
            assertTrue(Files.exists(workspaceRoot.resolve("employees/emp-free/note.txt")));

            // 2. Direct call on emp-policy WITH interrupt_on=["write_file"] in DB gets intercepted even without
            // HitlApprovalContext
            HarnessAgent policyAgent = factory.getOrCreateAgent("emp-policy");
            Msg stoppedReply = policyAgent
                    .call(
                            "Write note",
                            RuntimeContext.builder()
                                    .sessionId("policy-ses")
                                    .userId("u-policy")
                                    .build())
                    .block();
            assertNotNull(stoppedReply);
            assertFalse(Files.exists(workspaceRoot.resolve("employees/emp-policy/note.txt")));
            List<ToolApprovalRecord> policyApprovals = approvalRepo.listBySession("policy-ses");
            assertEquals(1, policyApprovals.size());
            assertEquals("medium", policyApprovals.get(0).riskLevel());
            assertEquals("write_file", policyApprovals.get(0).toolName());

            // 3. Expired approval cannot be approved and transitions to expired with 409 CONFLICT
            Instant past = Instant.now().minusSeconds(60);
            approvalRepo.create(new ToolApprovalRecord(
                    "apr-expired-1",
                    "sess-exp",
                    "run-exp",
                    "emp-policy",
                    "u-policy",
                    "tc-exp",
                    "write_file",
                    "{}",
                    "medium",
                    "pending",
                    null,
                    "",
                    past,
                    null,
                    past.minusSeconds(60),
                    past.minusSeconds(60)));
            HitlExecutionService service = new HitlExecutionService(factory, approvalRepo);
            WakerException expiredEx = assertThrows(
                    WakerException.class, () -> service.approveAndResume("apr-expired-1", "u-policy", "late"));
            assertEquals(ErrorCode.CONFLICT.code(), expiredEx.code());
            assertEquals(
                    "expired",
                    approvalRepo.findById("apr-expired-1").orElseThrow().status());
        }
    }

    @Test
    void handlesMultiToolBatchApprovalSequentiallyAndEvaluatesPolicyTiers() throws Exception {
        // 1. Verify ToolApprovalPolicy tier evaluations
        ToolApprovalPolicy defaultPolicy = new ToolApprovalPolicy();
        assertEquals(
                "critical",
                defaultPolicy
                        .evaluate("emp", "bash_exec", Map.of("command", "rm -rf /tmp/x"), List.of(), true)
                        .riskLevel());
        assertEquals(
                "high",
                defaultPolicy
                        .evaluate("emp", "shell_execute", Map.of("command", "ls -la"), List.of(), true)
                        .riskLevel());
        assertEquals(
                "high",
                defaultPolicy
                        .evaluate("emp", "delete_file", Map.of("path", "a.txt"), List.of(), true)
                        .riskLevel());
        assertEquals(
                "medium",
                defaultPolicy
                        .evaluate("emp", "write_file", Map.of("path", "a.txt", "content", "1"), List.of(), true)
                        .riskLevel());
        assertEquals(
                ToolApprovalPolicy.DecisionAction.ALLOW,
                defaultPolicy
                        .evaluate("emp", "read_file", Map.of("path", "a.txt"), List.of(), true)
                        .action());

        ToolApprovalPolicy redlinePolicy = new ToolApprovalPolicy(true);
        assertEquals(
                ToolApprovalPolicy.DecisionAction.DENY,
                redlinePolicy
                        .evaluate("emp", "bash", Map.of("command", "rm -rf /"), List.of(), true)
                        .action());

        // 2. Verify multi-tool batch suspension and sequential approval resumption
        InMemoryDigitalEmployeeRegistry registry = new InMemoryDigitalEmployeeRegistry();
        registry.save(DigitalEmployeeProfile.builder()
                .employeeId("hitl-batch")
                .name("HITL Batch")
                .allowedTools(List.of("filesystem", "shell"))
                .enabled(true)
                .build());

        Path workspaceRoot = tempDir.resolve("ws-batch");
        Path empWs = workspaceRoot.resolve("employees").resolve("hitl-batch");
        SandboxManager sandboxManager = new SandboxManager(SandboxProperties.builder()
                .mode("local")
                .workspaceRoot(workspaceRoot.resolve("employees").toString())
                .build());
        WakerSandboxToolkitFactory sandboxToolkitFactory = new WakerSandboxToolkitFactory(sandboxManager);

        InMemoryToolApprovalRepository approvalRepo = new InMemoryToolApprovalRepository();
        HitlToolApprovalHook hook = new HitlToolApprovalHook(approvalRepo, defaultPolicy);
        PriorityLlmLimiter limiter = new PriorityLlmLimiter(4);

        WakerLlmModelFactory modelFactory = modelName -> new PriorityGuardedModel(
                new Model() {
                    @Override
                    public Flux<ChatResponse> stream(
                            List<Msg> messages, List<ToolSchema> tools, GenerateOptions options) {
                        List<ToolResultBlock> results = messages.stream()
                                .flatMap(m -> m.getContentBlocks(ToolResultBlock.class).stream())
                                .toList();
                        if (results.isEmpty()) {
                            return Flux.just(ChatResponse.builder()
                                    .content(List.of(
                                            ToolUseBlock.builder()
                                                    .id("batch-write-1")
                                                    .name("write_file")
                                                    .input(Map.of("path", "step1.txt", "content", "STEP1_OK"))
                                                    .build(),
                                            ToolUseBlock.builder()
                                                    .id("batch-bash-2")
                                                    .name("bash")
                                                    .input(Map.of("command", "cat step1.txt > step2.txt"))
                                                    .build()))
                                    .finishReason("tool_calls")
                                    .build());
                        }
                        return Flux.just(ChatResponse.builder()
                                .content(List.of(TextBlock.builder()
                                        .text("Batch completed with " + results.size() + " tool results")
                                        .build()))
                                .finishReason("stop")
                                .build());
                    }

                    @Override
                    public String getModelName() {
                        return "batch-model";
                    }
                },
                limiter,
                5000L,
                true,
                LlmMetricsRecorder.noop(limiter));

        WakerRuntimeProperties properties = new WakerRuntimeProperties(workspaceRoot.toString(), "batch-model", 4);
        try (sandboxManager;
                DigitalEmployeeAgentFactory factory = new DigitalEmployeeAgentFactory(
                        registry,
                        modelFactory,
                        properties,
                        new InMemoryAgentStateStore(),
                        new AgentScopeStudioLifecycle(properties.studio()),
                        null,
                        null,
                        sandboxToolkitFactory,
                        null,
                        hook)) {

            HitlExecutionService executionService = new HitlExecutionService(factory, approvalRepo);
            HitlExecutionResult suspended = executionService.executeWithHitl(
                    "hitl-batch", "sess-batch-1", "u-batch", "Run two-step write and copy");
            assertEquals(HitlExecutionResult.Status.APPROVAL_REQUIRED, suspended.status());
            assertEquals(2, suspended.pendingApprovals().size());
            assertFalse(Files.exists(empWs.resolve("step1.txt")));
            assertFalse(Files.exists(empWs.resolve("step2.txt")));

            ToolApprovalRecord firstApproval = suspended.pendingApprovals().get(0);
            ToolApprovalRecord secondApproval = suspended.pendingApprovals().get(1);

            HitlExecutionResult afterFirst =
                    executionService.approveAndResume(firstApproval.id(), "u-batch", "First ok");
            assertEquals(HitlExecutionResult.Status.APPROVAL_REQUIRED, afterFirst.status());
            assertEquals(1, afterFirst.pendingApprovals().size());
            assertTrue(Files.exists(empWs.resolve("step1.txt")));
            assertFalse(Files.exists(empWs.resolve("step2.txt")));

            HitlExecutionResult afterSecond =
                    executionService.approveAndResume(secondApproval.id(), "u-batch", "Second ok");
            assertEquals(HitlExecutionResult.Status.COMPLETED, afterSecond.status());
            assertTrue(afterSecond.replyText().contains("Batch completed with 2 tool results"));
            assertTrue(Files.exists(empWs.resolve("step2.txt")));
            assertEquals("STEP1_OK", Files.readString(empWs.resolve("step2.txt"), StandardCharsets.UTF_8));
        }
    }

    @Test
    void respectsRuntimeApprovalModeAskAutoFullRedlineAndSessionGrantRevocation() throws Exception {
        // 1. Policy unit verification for ask / auto / full
        ToolApprovalPolicy policy = new ToolApprovalPolicy();
        assertEquals(
                ToolApprovalPolicy.DecisionAction.ASK,
                policy.evaluate(
                                "emp",
                                "write_file",
                                Map.of("path", "x.txt", "content", "1"),
                                List.of(),
                                false,
                                ToolApprovalPolicy.ApprovalMode.ASK)
                        .action());
        assertEquals(
                ToolApprovalPolicy.DecisionAction.ALLOW,
                policy.evaluate(
                                "emp",
                                "read_file",
                                Map.of("path", "x.txt"),
                                List.of(),
                                false,
                                ToolApprovalPolicy.ApprovalMode.ASK)
                        .action());
        assertEquals(
                ToolApprovalPolicy.DecisionAction.ALLOW,
                policy.evaluate(
                                "emp",
                                "write_file",
                                Map.of("path", "x.txt", "content", "1"),
                                List.of(),
                                false,
                                ToolApprovalPolicy.ApprovalMode.AUTO)
                        .action());
        assertEquals(
                ToolApprovalPolicy.DecisionAction.ASK,
                policy.evaluate(
                                "emp",
                                "bash",
                                Map.of("command", "rm -rf /tmp/foo"),
                                List.of(),
                                false,
                                ToolApprovalPolicy.ApprovalMode.AUTO)
                        .action());
        assertEquals(
                ToolApprovalPolicy.DecisionAction.ALLOW,
                policy.evaluate(
                                "emp",
                                "bash",
                                Map.of("command", "echo safe"),
                                List.of("bash"),
                                true,
                                ToolApprovalPolicy.ApprovalMode.FULL)
                        .action());
        assertEquals(
                ToolApprovalPolicy.DecisionAction.DENY,
                policy.evaluate(
                                "emp",
                                "bash",
                                Map.of("command", "rm -rf /"),
                                List.of(),
                                false,
                                ToolApprovalPolicy.ApprovalMode.FULL)
                        .action());

        // 2. Hook integration with RuntimeContext.approvalMode
        InMemoryDigitalEmployeeRegistry registry = new InMemoryDigitalEmployeeRegistry();
        registry.save(DigitalEmployeeProfile.builder()
                .employeeId("mode-emp")
                .name("Mode Emp")
                .allowedTools(List.of("filesystem", "shell"))
                .interruptOn(List.of("write_file"))
                .enabled(true)
                .build());

        Path workspaceRoot = tempDir.resolve("ws-approval-mode");
        SandboxManager sandboxManager = new SandboxManager(SandboxProperties.builder()
                .mode("local")
                .workspaceRoot(workspaceRoot.resolve("employees").toString())
                .build());
        WakerSandboxToolkitFactory sandboxToolkitFactory = new WakerSandboxToolkitFactory(sandboxManager);

        InMemoryToolApprovalRepository approvalRepo = new InMemoryToolApprovalRepository();
        HitlToolApprovalHook hook = new HitlToolApprovalHook(approvalRepo, policy, null, registry, Duration.ofHours(1));
        PriorityLlmLimiter limiter = new PriorityLlmLimiter(4);
        AtomicInteger seq = new AtomicInteger();

        WakerLlmModelFactory modelFactory = modelName -> new PriorityGuardedModel(
                new Model() {
                    @Override
                    public Flux<ChatResponse> stream(
                            List<Msg> messages, List<ToolSchema> tools, GenerateOptions options) {
                        String lastUser = messages.stream()
                                .filter(m -> m.getRole() == io.agentscope.core.message.MsgRole.USER)
                                .reduce((a, b) -> b)
                                .map(Msg::getTextContent)
                                .orElse("");
                        List<ToolResultBlock> results = messages.stream()
                                .flatMap(m -> m.getContentBlocks(ToolResultBlock.class).stream())
                                .toList();
                        if (results.isEmpty()) {
                            int id = seq.incrementAndGet();
                            if (lastUser.contains("[REDLINE]")) {
                                return Flux.just(ChatResponse.builder()
                                        .content(List.of(ToolUseBlock.builder()
                                                .id("tc-redline-" + id)
                                                .name("bash")
                                                .input(Map.of("command", "rm -rf /"))
                                                .build()))
                                        .finishReason("tool_calls")
                                        .build());
                            }
                            return Flux.just(ChatResponse.builder()
                                    .content(List.of(ToolUseBlock.builder()
                                            .id("tc-mode-" + id)
                                            .name("write_file")
                                            .input(Map.of("path", "mode-" + id + ".txt", "content", "ok"))
                                            .build()))
                                    .finishReason("tool_calls")
                                    .build());
                        }
                        String out = results.get(results.size() - 1).getOutput().toString();
                        return Flux.just(ChatResponse.builder()
                                .content(List.of(TextBlock.builder()
                                        .text("RESULT:" + out)
                                        .build()))
                                .finishReason("stop")
                                .build());
                    }

                    @Override
                    public String getModelName() {
                        return "approval-mode-model";
                    }
                },
                limiter,
                5000L,
                true,
                LlmMetricsRecorder.noop(limiter));

        WakerRuntimeProperties properties =
                new WakerRuntimeProperties(workspaceRoot.toString(), "approval-mode-model", 4);
        try (sandboxManager;
                DigitalEmployeeAgentFactory factory = new DigitalEmployeeAgentFactory(
                        registry,
                        modelFactory,
                        properties,
                        new InMemoryAgentStateStore(),
                        new AgentScopeStudioLifecycle(properties.studio()),
                        null,
                        null,
                        sandboxToolkitFactory,
                        null,
                        hook)) {

            HarnessAgent agent = factory.getOrCreateAgent("mode-emp");

            // ask mode suspends write_file and persists a pending approval
            agent.call(
                            "write under ask",
                            RuntimeContext.builder()
                                    .sessionId("ses-mode-ask")
                                    .userId("u-1")
                                    .put("approvalMode", "ask")
                                    .build())
                    .block();
            List<ToolApprovalRecord> askRecords = approvalRepo.listBySession("ses-mode-ask");
            assertEquals(1, askRecords.size());
            assertEquals("pending", askRecords.get(0).status());

            // full mode skips per-run interception and writes directly
            Msg fullReply = agent.call(
                            "write under full",
                            RuntimeContext.builder()
                                    .sessionId("ses-mode-full")
                                    .userId("u-1")
                                    .put("approvalMode", "full")
                                    .build())
                    .block();
            assertNotNull(fullReply);
            assertTrue(fullReply.getTextContent().startsWith("RESULT:"));
            assertTrue(approvalRepo.listBySession("ses-mode-full").isEmpty());

            // full mode still enforces critical security redlines (DENY)
            Msg redlineReply = agent.call(
                            "[REDLINE] nuke root",
                            RuntimeContext.builder()
                                    .sessionId("ses-mode-redline")
                                    .userId("u-1")
                                    .put("approvalMode", "full")
                                    .build())
                    .block();
            assertNotNull(redlineReply);
            assertTrue(
                    redlineReply.getTextContent().contains("blocked by security policy"),
                    "Expected redline block under full mode: " + redlineReply.getTextContent());

            // HitlExecutionService revokeSessionGrants revokes approved grants safely
            HitlExecutionService execSvc = new HitlExecutionService(factory, approvalRepo);
            assertEquals(0, execSvc.revokeSessionGrants("ses-no-grants", "u-1", "u-1"));
            Instant now = Instant.now();
            approvalRepo.create(new ToolApprovalRecord(
                    "apr-sess-grant",
                    "ses-mode-ask",
                    "run-g",
                    "mode-emp",
                    "u-1",
                    "tc-g",
                    "write_file",
                    "{}",
                    "medium",
                    "approved",
                    "u-1",
                    "ok",
                    now.plusSeconds(600),
                    now,
                    now,
                    now));
            assertEquals(1, execSvc.revokeSessionGrants("ses-mode-ask", "u-1", "u-1"));
            assertEquals(
                    "revoked",
                    approvalRepo.findById("apr-sess-grant").orElseThrow().status());

            // Replay protection binds to tool name + argument fingerprint: reusing an approved toolCallId with tampered
            // args is intercepted
            approvalRepo.create(new ToolApprovalRecord(
                    "apr-bound-1",
                    "ses-replay-check",
                    "run-r1",
                    "mode-emp",
                    "u-1",
                    "tc-mode-999",
                    "write_file",
                    "{\"path\":\"safe.txt\",\"content\":\"hello\"}",
                    "medium",
                    "approved",
                    "u-1",
                    "approved safe path only",
                    now.plusSeconds(600),
                    now,
                    now,
                    now));
            io.agentscope.core.hook.PostReasoningEvent replayEvent = new io.agentscope.core.hook.PostReasoningEvent(
                    agent,
                    " approval-mode-model",
                    null,
                    Msg.builder()
                            .role(io.agentscope.core.message.MsgRole.ASSISTANT)
                            .content(ToolUseBlock.builder()
                                    .id("tc-mode-999")
                                    .name("write_file")
                                    .input(Map.of("path", "tampered.txt", "content", "pwned"))
                                    .build())
                            .build());
            HitlApprovalContext replayCtx = HitlApprovalContext.builder()
                    .sessionId("ses-replay-check")
                    .runId("run-r2")
                    .userId("u-1")
                    .employeeId("mode-emp")
                    .hitlEnabled(true)
                    .build();
            hook.boundToEmployee("mode-emp")
                    .onEvent(replayEvent)
                    .contextWrite(HitlApprovalContext.reactorContext(replayCtx))
                    .block();
            assertTrue(replayEvent.isStopRequested(), "Tampered arguments reusing approved toolCallId must be stopped");
            assertEquals(1, replayCtx.pendingApprovals().size());
        }
    }
}
