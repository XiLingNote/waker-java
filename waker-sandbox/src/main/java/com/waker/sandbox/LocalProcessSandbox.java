package com.waker.sandbox;

import com.waker.common.error.ErrorCode;
import com.waker.common.error.WakerException;
import java.io.IOException;
import java.io.InputStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * Local OS-process sandbox backed by a per-workspace isolated directory.
 * Enforces environment sanitization, timeout tree termination, UTF-8 safe output truncation, and path validation.
 */
public final class LocalProcessSandbox implements Sandbox {

    private static final Logger log = LoggerFactory.getLogger(LocalProcessSandbox.class);
    private static final String SHELL_BINARY = Files.isExecutable(Path.of("/bin/bash")) ? "/bin/bash" : "/bin/sh";

    private final String workspaceId;
    private final Path workspaceDir;
    private final SandboxProperties properties;
    private final AtomicReference<Instant> lastUsedAt = new AtomicReference<>(Instant.now());
    private final AtomicBoolean alive = new AtomicBoolean(true);
    private final Set<Process> activeProcesses = ConcurrentHashMap.newKeySet();

    public LocalProcessSandbox(String workspaceId, Path workspaceDir, SandboxProperties properties) {
        this.workspaceId = Objects.requireNonNull(workspaceId, "workspaceId must not be null");
        this.workspaceDir = Objects.requireNonNull(workspaceDir, "workspaceDir must not be null")
                .toAbsolutePath()
                .normalize();
        this.properties = Objects.requireNonNull(properties, "properties must not be null");
        try {
            Files.createDirectories(this.workspaceDir);
        } catch (IOException ex) {
            throw new WakerException(
                    ErrorCode.SANDBOX_EXECUTION_ERROR, "Failed to initialize sandbox workspace for " + workspaceId, ex);
        }
    }

    @Override
    public String workspaceId() {
        return workspaceId;
    }

    @Override
    public Path workspaceDir() {
        return workspaceDir;
    }

    @Override
    public SandboxCommandResult execute(
            String command, Integer timeoutSeconds, Map<String, String> env, CommandScope commandScope) {
        if (!alive.get()) {
            throw new WakerException(ErrorCode.SANDBOX_EXECUTION_ERROR, "Sandbox has been destroyed");
        }
        if (command == null || command.isBlank()) {
            throw new WakerException(ErrorCode.INVALID_ARGUMENT, "Command must not be blank");
        }
        if (commandScope != null && commandScope.isCancelled()) {
            throw new WakerException(
                    ErrorCode.GRAPH_EXECUTION_CANCELLED, "Run was cancelled before sandbox command started");
        }

        touch();
        int effectiveTimeout = properties.clampTimeout(timeoutSeconds);
        int maxBytes = properties.maxOutputBytes();
        long startNanos = System.nanoTime();

        ProcessBuilder pb = new ProcessBuilder(SHELL_BINARY, "-c", command);
        pb.directory(workspaceDir.toFile());
        pb.environment().clear();
        pb.environment().putAll(EnvPolicy.sanitize(System.getenv(), env, resolveTrustedExtraPathDirs(env)));
        pb.environment().put("WORKSPACE_DIR", workspaceDir.toString());

        Process process;
        try {
            process = pb.start();
        } catch (IOException ex) {
            throw new WakerException(ErrorCode.SANDBOX_EXECUTION_ERROR, "Failed to start sandbox command", ex);
        }

        activeProcesses.add(process);
        BoundedByteBuffer stdoutBuf = new BoundedByteBuffer(maxBytes);
        BoundedByteBuffer stderrBuf = new BoundedByteBuffer(maxBytes);

        Thread stdoutReader = Thread.startVirtualThread(() -> drainStream(process.getInputStream(), stdoutBuf));
        Thread stderrReader = Thread.startVirtualThread(() -> drainStream(process.getErrorStream(), stderrBuf));

        AutoCloseable cancelReg =
                commandScope == null ? () -> {} : commandScope.registerCancelHook(() -> killProcessTree(process));

        boolean timedOut = false;
        int exitCode = -1;
        try {
            boolean finished = process.waitFor(effectiveTimeout, TimeUnit.SECONDS);
            if (!finished) {
                timedOut = true;
                killProcessTree(process);
                process.waitFor(3, TimeUnit.SECONDS);
            } else {
                exitCode = process.exitValue();
            }
            stdoutReader.join(2000);
            stderrReader.join(2000);
        } catch (InterruptedException ex) {
            Thread.currentThread().interrupt();
            killProcessTree(process);
            throw new WakerException(ErrorCode.GRAPH_EXECUTION_CANCELLED, "Sandbox command interrupted", ex);
        } finally {
            activeProcesses.remove(process);
            try {
                cancelReg.close();
            } catch (Exception ex) {
                log.debug("Failed to close cancel hook registration: {}", ex.getMessage());
            }
            touch();
        }

        Utf8ByteTruncator.TruncationResult stdoutRes = stdoutBuf.toTruncatedResult();
        Utf8ByteTruncator.TruncationResult stderrRes = stderrBuf.toTruncatedResult();
        long durationMs = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - startNanos);
        boolean truncated = stdoutRes.truncated() || stderrRes.truncated();

        return new SandboxCommandResult(
                timedOut ? 124 : exitCode, stdoutRes.text(), stderrRes.text(), timedOut, truncated, durationMs);
    }

    @Override
    public Path resolvePath(String relativePath) {
        return SafePathValidator.resolveWithinRoot(workspaceDir, relativePath);
    }

    @Override
    public Instant lastUsedAt() {
        return lastUsedAt.get();
    }

    @Override
    public void touch() {
        lastUsedAt.set(Instant.now());
    }

    @Override
    public boolean isAlive() {
        return alive.get();
    }

    @Override
    public void destroy() {
        if (alive.compareAndSet(true, false)) {
            for (Process process : List.copyOf(activeProcesses)) {
                killProcessTree(process);
            }
            activeProcesses.clear();
        }
    }

    static void killProcessTree(Process process) {
        if (process == null) {
            return;
        }
        try {
            List<ProcessHandle> descendants = process.toHandle().descendants().toList();
            for (ProcessHandle descendant : descendants) {
                descendant.destroyForcibly();
            }
        } catch (Exception ignored) {
            // Best-effort descendant cleanup
        }
        process.destroyForcibly();
        try {
            process.toHandle().descendants().forEach(ProcessHandle::destroyForcibly);
        } catch (Exception ignored) {
            // Best-effort second-pass descendant cleanup
        }
    }

    private static List<String> resolveTrustedExtraPathDirs(Map<String, String> env) {
        if (env == null || !env.containsKey(DwsUserProfileEnvProvider.ENV_DWS_CONFIG_DIR)) {
            return List.of();
        }
        String userHome = System.getProperty("user.home");
        if (userHome == null || userHome.isBlank()) {
            return List.of();
        }
        Path localBin = Path.of(userHome, ".local", "bin").toAbsolutePath().normalize();
        if (Files.isExecutable(localBin.resolve("dws"))) {
            return List.of(localBin.toString());
        }
        return List.of();
    }

    private static void drainStream(InputStream in, BoundedByteBuffer target) {
        byte[] chunk = new byte[4096];
        try (InputStream stream = in) {
            int n;
            while ((n = stream.read(chunk)) != -1) {
                target.append(chunk, 0, n);
            }
        } catch (IOException ignored) {
            // Stream closed on process termination
        }
    }
}
