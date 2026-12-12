package com.waker.sandbox.tools;

import com.waker.common.error.ErrorCode;
import com.waker.common.error.WakerException;
import com.waker.sandbox.CommandScope;
import com.waker.sandbox.SafePathValidator;
import com.waker.sandbox.Sandbox;
import com.waker.sandbox.SandboxClientLease;
import com.waker.sandbox.SandboxCommandResult;
import com.waker.sandbox.SandboxEnvProvider;
import com.waker.sandbox.SandboxExecutionContext;
import com.waker.sandbox.SandboxManager;
import com.waker.sandbox.SandboxProperties;
import com.waker.sandbox.SandboxRunner;
import com.waker.sandbox.Utf8ByteTruncator;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.Map;
import java.util.Objects;
import java.util.concurrent.TimeUnit;

/**
 * Executes controlled shell commands via {@link SandboxRunner}, {@link SandboxManager}, or {@link Sandbox},
 * enforcing parameter & working-directory validation, timeout clamping, and UTF-8 safe output truncation.
 */
public final class BashTool {

    @FunctionalInterface
    private interface CommandExecutor {
        SandboxCommandResult execute(
                String command, String safeWorkingDir, int effectiveTimeoutSeconds, CommandScope scope);
    }

    private final CommandExecutor executor;
    private final SandboxProperties properties;

    public BashTool(Sandbox sandbox) {
        this(sandbox, SandboxProperties.defaults(), SandboxEnvProvider.NOOP);
    }

    public BashTool(Sandbox sandbox, SandboxProperties properties) {
        this(sandbox, properties, SandboxEnvProvider.NOOP);
    }

    public BashTool(Sandbox sandbox, SandboxProperties properties, SandboxEnvProvider envProvider) {
        Objects.requireNonNull(sandbox, "sandbox must not be null");
        this.properties = Objects.requireNonNull(properties, "properties must not be null");
        SandboxEnvProvider effectiveProvider = envProvider == null ? SandboxEnvProvider.NOOP : envProvider;
        this.executor = (command, safeWorkingDir, timeoutSeconds, scope) -> {
            if (!".".equals(safeWorkingDir)) {
                Path targetDir = sandbox.resolvePath(safeWorkingDir);
                if (!Files.exists(targetDir) || !Files.isDirectory(targetDir)) {
                    throw new WakerException(
                            ErrorCode.NOT_FOUND, "Working directory does not exist: " + safeWorkingDir);
                }
            }
            String effectiveCommand = wrapWorkingDirectory(command, safeWorkingDir);
            Map<String, String> env = resolveSafeEnv(effectiveProvider, sandbox.workspaceId());
            return sandbox.execute(effectiveCommand, timeoutSeconds, env, scope);
        };
    }

    public BashTool(SandboxManager sandboxManager, String workspaceId) {
        this(sandboxManager, workspaceId, SandboxEnvProvider.NOOP);
    }

    public BashTool(SandboxManager sandboxManager, String workspaceId, SandboxEnvProvider envProvider) {
        Objects.requireNonNull(sandboxManager, "sandboxManager must not be null");
        String safeWorkspaceId = requireWorkspaceId(workspaceId);
        this.properties = sandboxManager.properties();
        SandboxEnvProvider effectiveProvider = envProvider == null ? SandboxEnvProvider.NOOP : envProvider;
        this.executor = (command, safeWorkingDir, timeoutSeconds, scope) -> {
            try (SandboxClientLease lease = sandboxManager.acquire(safeWorkspaceId, scope)) {
                Sandbox sandbox = lease.sandbox();
                if (!".".equals(safeWorkingDir)) {
                    Path targetDir = sandbox.resolvePath(safeWorkingDir);
                    if (!Files.exists(targetDir) || !Files.isDirectory(targetDir)) {
                        throw new WakerException(
                                ErrorCode.NOT_FOUND, "Working directory does not exist: " + safeWorkingDir);
                    }
                }
                String effectiveCommand = wrapWorkingDirectory(command, safeWorkingDir);
                Map<String, String> env = resolveSafeEnv(effectiveProvider, safeWorkspaceId);
                return sandbox.execute(effectiveCommand, timeoutSeconds, env, scope);
            }
        };
    }

    public BashTool(SandboxRunner sandboxRunner, String workspaceId, SandboxProperties properties) {
        Objects.requireNonNull(sandboxRunner, "sandboxRunner must not be null");
        String safeWorkspaceId = requireWorkspaceId(workspaceId);
        this.properties = Objects.requireNonNull(properties, "properties must not be null");
        this.executor = (command, safeWorkingDir, timeoutSeconds, scope) -> {
            if (scope != null && scope.isCancelled()) {
                throw new WakerException(
                        ErrorCode.GRAPH_EXECUTION_CANCELLED, "Run was cancelled before bash command started");
            }
            long startNanos = System.nanoTime();
            String effectiveCommand = wrapWorkingDirectory(command, safeWorkingDir);
            SandboxRunner.ExecResult raw =
                    sandboxRunner.execute(safeWorkspaceId, effectiveCommand, Duration.ofSeconds(timeoutSeconds));
            long durationMs = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - startNanos);
            return new SandboxCommandResult(
                    raw.exitCode(), raw.stdout(), raw.stderr(), raw.timedOut(), false, durationMs);
        };
    }

    public SandboxCommandResult run(String command) {
        return run(command, null, null, null);
    }

    public SandboxCommandResult run(String command, Integer timeoutSeconds, CommandScope scope) {
        return run(command, null, timeoutSeconds, scope);
    }

    public SandboxCommandResult run(
            String command, String workingDirectory, Integer timeoutSeconds, CommandScope scope) {
        if (command == null || command.isBlank()) {
            throw new WakerException(ErrorCode.INVALID_ARGUMENT, "Command must not be blank");
        }
        if (timeoutSeconds != null && timeoutSeconds <= 0) {
            throw new WakerException(ErrorCode.INVALID_ARGUMENT, "Timeout seconds must be positive");
        }
        String safeWorkingDir = SafePathValidator.validateRelativeWorkingDir(workingDirectory);
        int effectiveTimeout = properties.clampTimeout(timeoutSeconds);

        SandboxCommandResult raw = executor.execute(command, safeWorkingDir, effectiveTimeout, scope);
        int maxBytes = properties.maxOutputBytes();
        Utf8ByteTruncator.TruncationResult stdoutRes = Utf8ByteTruncator.truncate(raw.stdout(), maxBytes);
        Utf8ByteTruncator.TruncationResult stderrRes = Utf8ByteTruncator.truncate(raw.stderr(), maxBytes);
        boolean truncated = raw.truncated() || stdoutRes.truncated() || stderrRes.truncated();

        return new SandboxCommandResult(
                raw.exitCode(), stdoutRes.text(), stderrRes.text(), raw.timedOut(), truncated, raw.durationMs());
    }

    static String wrapWorkingDirectory(String command, String safeWorkingDir) {
        if (safeWorkingDir == null || safeWorkingDir.isBlank() || ".".equals(safeWorkingDir)) {
            return command;
        }
        String quotedDir = "'" + safeWorkingDir.replace("'", "'\"'\"'") + "'";
        return "cd " + quotedDir + " && {\n" + command + "\n}";
    }

    private static Map<String, String> resolveSafeEnv(SandboxEnvProvider envProvider, String workspaceId) {
        if (envProvider == null) {
            return Map.of();
        }
        Map<String, String> resolved = envProvider.resolveEnv(workspaceId, SandboxExecutionContext.currentUserId());
        return resolved == null ? Map.of() : resolved;
    }

    private static String requireWorkspaceId(String workspaceId) {
        if (workspaceId == null || workspaceId.isBlank()) {
            throw new WakerException(ErrorCode.INVALID_ARGUMENT, "workspaceId must not be blank");
        }
        return workspaceId.trim();
    }
}
