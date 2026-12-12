package com.waker.runtime.agent;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.waker.knowledge.KnowledgeGateway;
import com.waker.knowledge.config.WakerKnowledgeAutoConfiguration;
import com.waker.knowledge.memory.DeerMemService;
import com.waker.knowledge.tool.KnowledgeToolFactory;
import com.waker.runtime.config.WakerRuntimeAutoConfiguration;
import com.waker.runtime.employee.DigitalEmployeeProfile;
import com.waker.runtime.employee.DigitalEmployeeRegistry;
import com.waker.sandbox.SandboxManager;
import com.waker.sandbox.SandboxRunner;
import com.waker.sandbox.adapter.WakerSandboxToolkitFactory;
import io.agentscope.core.message.ToolResultBlock;
import io.agentscope.core.message.ToolUseBlock;
import io.agentscope.core.tool.ToolCallParam;
import io.agentscope.harness.agent.HarnessAgent;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import java.util.Set;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.boot.autoconfigure.AutoConfigurations;
import org.springframework.boot.test.context.runner.ApplicationContextRunner;

class Wave2RuntimeIntegrationTest {

    @TempDir
    Path tempDir;

    private final ApplicationContextRunner contextRunner = new ApplicationContextRunner()
            .withConfiguration(
                    AutoConfigurations.of(WakerKnowledgeAutoConfiguration.class, WakerRuntimeAutoConfiguration.class));

    @Test
    void autoConfiguresFullWave2StackAndEnforcesPerEmployeeToolGating() {
        contextRunner
                .withPropertyValues(
                        "waker.runtime.workspace-root=" + tempDir.resolve("workspace"),
                        "waker.runtime.skills.shared-root=" + tempDir.resolve("skills-shared"),
                        "waker.runtime.skills.employees-root=" + tempDir.resolve("skills-employees"))
                .run(ctx -> {
                    assertNotNull(ctx.getBean(SandboxManager.class));
                    assertNotNull(ctx.getBean(SandboxRunner.class));
                    assertNotNull(ctx.getBean(WakerSandboxToolkitFactory.class));
                    assertNotNull(ctx.getBean(KnowledgeGateway.class));
                    assertNotNull(ctx.getBean(DeerMemService.class));
                    assertNotNull(ctx.getBean(KnowledgeToolFactory.class));

                    DigitalEmployeeRegistry registry = ctx.getBean(DigitalEmployeeRegistry.class);
                    DigitalEmployeeAgentFactory factory = ctx.getBean(DigitalEmployeeAgentFactory.class);

                    // 1. Employee with empty allowedTools must stay locked down
                    registry.save(DigitalEmployeeProfile.builder()
                            .employeeId("locked-down-bot")
                            .name("Locked Down Bot")
                            .role("Zero-Privilege Employee")
                            .enabled(true)
                            .build());
                    HarnessAgent lockedDown = factory.getOrCreateAgent("locked-down-bot");
                    Set<String> lockedDownTools = lockedDown.getToolkit().getToolNames();
                    assertFalse(lockedDownTools.contains("bash"));
                    assertFalse(lockedDownTools.contains("write_file"));
                    assertFalse(lockedDownTools.contains("web_fetch"));
                    assertFalse(lockedDownTools.contains("knowledge_search"));
                    assertFalse(lockedDownTools.contains("memory_save"));

                    // Built-in research-analyst receives out-of-the-box research capabilities
                    HarnessAgent analyst = factory.getOrCreateAgent("research-analyst");
                    Set<String> analystTools = analyst.getToolkit().getToolNames();
                    assertTrue(analystTools.contains("bash"));
                    assertTrue(analystTools.contains("write_file"));
                    assertTrue(analystTools.contains("web_fetch"));
                    assertTrue(analystTools.contains("knowledge_search"));
                    assertTrue(analystTools.contains("memory_save"));

                    // 2. Full-capability employee gets sandbox + knowledge + DeerMem tools
                    registry.save(DigitalEmployeeProfile.builder()
                            .employeeId("wave2-ops")
                            .name("Wave2 Ops")
                            .role("Integrated Ops Employee")
                            .allowedTools(List.of("filesystem", "shell", "web", "knowledge", "memory"))
                            .enabled(true)
                            .build());

                    HarnessAgent ops = factory.getOrCreateAgent("wave2-ops");
                    Set<String> opsTools = ops.getToolkit().getToolNames();
                    assertTrue(opsTools.contains("write_file"));
                    assertTrue(opsTools.contains("read_file"));
                    assertTrue(opsTools.contains("bash"));
                    assertTrue(opsTools.contains("web_fetch"));
                    assertTrue(opsTools.contains("knowledge_search"));
                    assertTrue(opsTools.contains("memory_save"));
                    assertTrue(opsTools.contains("memory_search"));
                    assertTrue(opsTools.contains("memory_promote"));

                    // Verify live sandbox write_file + read_file + bash execution via Toolkit
                    ToolResultBlock writeRes =
                            callTool(ops, "write_file", Map.of("path", "notes/status.txt", "content", "wave2-ok"));
                    assertNotNull(writeRes);
                    assertFalse(writeRes.getOutput().toString().contains("ERROR"));

                    ToolResultBlock readRes = callTool(ops, "read_file", Map.of("path", "notes/status.txt"));
                    assertTrue(readRes.getOutput().toString().contains("wave2-ok"));

                    ToolResultBlock bashRes = callTool(ops, "bash", Map.of("command", "cat notes/status.txt"));
                    assertTrue(bashRes.getOutput().toString().contains("wave2-ok"));

                    // Verify DeerMem memory_save -> memory_search via Toolkit
                    ToolResultBlock saveMemRes = callTool(
                            ops,
                            "memory_save",
                            Map.of("userId", "u-alice", "factText", "Production clusters run on ARM64 Linux."));
                    assertTrue(saveMemRes.getOutput().toString().contains("ARM64 Linux"));

                    ToolResultBlock searchMemRes =
                            callTool(ops, "memory_search", Map.of("userId", "u-alice", "query", "ARM64"));
                    assertTrue(searchMemRes.getOutput().toString().contains("ARM64 Linux"));

                    // Verify fine-grained knowledge-only gating does not expose memory tools
                    registry.save(DigitalEmployeeProfile.builder()
                            .employeeId("kb-only")
                            .name("KB Reader")
                            .allowedTools(List.of("knowledge"))
                            .enabled(true)
                            .build());
                    HarnessAgent kbOnly = factory.getOrCreateAgent("kb-only");
                    assertTrue(kbOnly.getToolkit().getToolNames().contains("knowledge_search"));
                    assertFalse(kbOnly.getToolkit().getToolNames().contains("memory_save"));
                    assertFalse(kbOnly.getToolkit().getToolNames().contains("bash"));
                });
    }

    private static ToolResultBlock callTool(HarnessAgent agent, String name, Map<String, Object> input) {
        ToolCallParam param = ToolCallParam.builder()
                .toolUseBlock(ToolUseBlock.builder()
                        .id("call-" + name)
                        .name(name)
                        .input(input)
                        .build())
                .input(input)
                .build();
        return agent.getToolkit().callTool(param).block();
    }
}
