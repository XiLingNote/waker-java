package com.waker.sandbox.adapter;

import com.waker.sandbox.SandboxCommandResult;
import com.waker.sandbox.tools.BashTool;
import io.agentscope.core.tool.Tool;
import io.agentscope.core.tool.ToolParam;
import java.util.Objects;

/**
 * AgentScope {@code @Tool} adapter exposing sandboxed shell command execution.
 */
public final class ShellToolAdapter {

    private final BashTool bashTool;

    public ShellToolAdapter(BashTool bashTool) {
        this.bashTool = Objects.requireNonNull(bashTool, "bashTool must not be null");
    }

    @Tool(
            name = "bash",
            description = "Execute a shell command inside the isolated workspace sandbox.",
            readOnly = false)
    public SandboxCommandResult bash(
            @ToolParam(name = "command", description = "Shell command to execute") String command,
            @ToolParam(
                            name = "working_directory",
                            description = "Relative working directory inside workspace (default '.')",
                            required = false)
                    String workingDirectory,
            @ToolParam(name = "timeout_seconds", description = "Execution timeout in seconds", required = false)
                    Integer timeoutSeconds) {
        return bashTool.run(command, workingDirectory, timeoutSeconds, null);
    }
}
