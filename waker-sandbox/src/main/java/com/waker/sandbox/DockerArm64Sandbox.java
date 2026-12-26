package com.waker.sandbox;

import com.github.dockerjava.api.DockerClient;
import com.github.dockerjava.api.async.ResultCallback;
import com.github.dockerjava.api.command.CreateContainerCmd;
import com.github.dockerjava.api.command.CreateContainerResponse;
import com.github.dockerjava.api.command.ExecCreateCmdResponse;
import com.github.dockerjava.api.command.InspectExecResponse;
import com.github.dockerjava.api.model.AccessMode;
import com.github.dockerjava.api.model.Bind;
import com.github.dockerjava.api.model.Frame;
import com.github.dockerjava.api.model.HostConfig;
import com.github.dockerjava.api.model.StreamType;
import com.github.dockerjava.api.model.Volume;
import com.github.dockerjava.core.DefaultDockerClientConfig;
import com.github.dockerjava.core.DockerClientImpl;
import com.github.dockerjava.httpclient5.ApacheDockerHttpClient;
import com.waker.common.error.ErrorCode;
import com.waker.common.error.WakerException;
import java.io.IOException;
import java.net.URI;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * Multi-arch Docker-backed workspace-isolated sandbox using docker-java (httpclient5 transport).
 * Supports per-workspace bind mount, optional personal notes mount (ro/rw), CPU/memory/PIDs quotas,
 * timeout kill, environment variable allowlisting, and UTF-8 boundary-safe output truncation.
 */
public final class DockerArm64Sandbox implements Sandbox {

    private static final Logger log = LoggerFactory.getLogger(DockerArm64Sandbox.class);
    public static final String CONTAINER_WORKSPACE = "/workspace";

    private final String workspaceId;
    private final Path workspaceDir;
    private final SandboxProperties properties;
    private final DockerClient dockerClient;
    private final String containerId;
    private final AtomicReference<Instant> lastUsedAt = new AtomicReference<>(Instant.now());
    private final AtomicBoolean alive = new AtomicBoolean(true);

    public DockerArm64Sandbox(String workspaceId, Path workspaceDir, SandboxProperties properties) {
        this(workspaceId, workspaceDir, properties, createDefaultClient(properties));
    }

    public DockerArm64Sandbox(
            String workspaceId, Path workspaceDir, SandboxProperties properties, DockerClient dockerClient) {
        this.workspaceId = Objects.requireNonNull(workspaceId, "workspaceId must not be null");
        this.workspaceDir = Objects.requireNonNull(workspaceDir, "workspaceDir must not be null")
                .toAbsolutePath()
                .normalize();
        this.properties = Objects.requireNonNull(properties, "properties must not be null");
        this.dockerClient = Objects.requireNonNull(dockerClient, "dockerClient must not be null");
        try {
            Files.createDirectories(this.workspaceDir);
        } catch (IOException ex) {
            throw new WakerException(
                    ErrorCode.SANDBOX_EXECUTION_ERROR, "Failed to create workspace dir for " + workspaceId, ex);
        }
        this.containerId = startContainer();
    }

    public static DockerClient createDefaultClient(SandboxProperties properties) {
        DefaultDockerClientConfig config = DefaultDockerClientConfig.createDefaultConfigBuilder()
                .withDockerHost(properties.dockerHost())
                .build();
        ApacheDockerHttpClient httpClient = new ApacheDockerHttpClient.Builder()
                .dockerHost(URI.create(properties.dockerHost()))
                .maxConnections(32)
                .connectionTimeout(Duration.ofSeconds(10))
                .responseTimeout(Duration.ofSeconds(properties.maxTimeoutSeconds() + 10L))
                .build();
        return DockerClientImpl.getInstance(config, httpClient);
    }

    private String startContainer() {
        List<Bind> binds = buildBinds(workspaceDir, properties);
        HostConfig hostConfig = HostConfig.newHostConfig()
                .withBinds(binds)
                .withMemory(properties.memoryLimitBytes())
                .withCpuQuota(properties.cpuQuota())
                .withCpuPeriod(100_000L)
                .withPidsLimit(properties.pidsLimit())
                .withNetworkMode(properties.networkMode())
                .withPrivileged(false)
                .withAutoRemove(true);

        String containerName = "waker-sandbox-" + sanitizeName(workspaceId);
        try {
            CreateContainerCmd createCmd = dockerClient
                    .createContainerCmd(properties.image())
                    .withName(containerName)
                    .withPlatform(properties.platform())
                    .withWorkingDir(CONTAINER_WORKSPACE)
                    .withCmd("sleep", "infinity")
                    .withHostConfig(hostConfig)
                    .withEnv(toEnvList(EnvPolicy.sanitize(System.getenv(), Map.of())));
            CreateContainerResponse created = createCmd.exec();
            dockerClient.startContainerCmd(created.getId()).exec();
            log.info(
                    "Started Docker sandbox container {} (platform={}) for workspace {}",
                    created.getId(),
                    properties.platform(),
                    workspaceId);
            return created.getId();
        } catch (Exception ex) {
            throw new WakerException(
                    ErrorCode.SANDBOX_EXECUTION_ERROR,
                    "Failed to start Docker sandbox container (platform="
                            + properties.platform()
                            + ") for workspace "
                            + workspaceId,
                    ex);
        }
    }

    static List<Bind> buildBinds(Path workspaceDir, SandboxProperties properties) {
        List<Bind> binds = new ArrayList<>();
        binds.add(new Bind(workspaceDir.toString(), new Volume(CONTAINER_WORKSPACE), AccessMode.rw));

        if (properties.notesHostDir() != null && !properties.notesHostDir().isBlank()) {
            Path notesPath = Path.of(properties.notesHostDir()).toAbsolutePath().normalize();
            if (Files.exists(notesPath)) {
                AccessMode mode = properties.notesReadOnly() ? AccessMode.ro : AccessMode.rw;
                binds.add(new Bind(notesPath.toString(), new Volume(properties.notesContainerPath()), mode));
            } else {
                log.warn("Configured notesHostDir does not exist, skipping bind mount: {}", notesPath);
            }
        }
        return binds;
    }

    static String buildKillCommand(String execTag) {
        return "pkill -9 -f '" + execTag + "' 2>/dev/null || "
                + "for p in /proc/[0-9]*; do grep -qa '" + execTag
                + "' \"$p/environ\" 2>/dev/null && kill -9 \"${p##*/}\" 2>/dev/null; done; true";
    }

    @Override
    public String workspaceId() {
        return workspaceId;
    }

    @Override
    public Path workspaceDir() {
        return workspaceDir;
    }

    public String containerId() {
        return containerId;
    }

    @Override
    public SandboxCommandResult execute(
            String command, Integer timeoutSeconds, Map<String, String> env, CommandScope commandScope) {
        if (!alive.get()) {
            throw new WakerException(ErrorCode.SANDBOX_EXECUTION_ERROR, "Docker sandbox has been destroyed");
        }
        if (command == null || command.isBlank()) {
            throw new WakerException(ErrorCode.INVALID_ARGUMENT, "Command must not be blank");
        }
        if (commandScope != null && commandScope.isCancelled()) {
            throw new WakerException(
                    ErrorCode.GRAPH_EXECUTION_CANCELLED, "Run was cancelled before docker command started");
        }

        touch();
        int effectiveTimeout = properties.clampTimeout(timeoutSeconds);
        int maxBytes = properties.maxOutputBytes();
        long startNanos = System.nanoTime();

        String execTag = "wakerexec_" + System.nanoTime();
        Map<String, String> sanitizedEnv = EnvPolicy.sanitize(System.getenv(), env);
        List<String> envList = new ArrayList<>(toEnvList(sanitizedEnv));
        envList.add("WAKER_EXEC_TAG=" + execTag);

        ExecCreateCmdResponse execCreated = dockerClient
                .execCreateCmd(containerId)
                .withAttachStdout(true)
                .withAttachStderr(true)
                .withWorkingDir(CONTAINER_WORKSPACE)
                .withEnv(envList)
                .withCmd("sh", "-c", command)
                .exec();

        BoundedByteBuffer stdoutBuf = new BoundedByteBuffer(maxBytes);
        BoundedByteBuffer stderrBuf = new BoundedByteBuffer(maxBytes);
        CountDownLatch latch = new CountDownLatch(1);
        AtomicBoolean cancelledByScope = new AtomicBoolean(false);

        ResultCallback.Adapter<Frame> callback = new ResultCallback.Adapter<>() {
            @Override
            public void onNext(Frame frame) {
                byte[] payload = frame.getPayload();
                if (payload == null) {
                    return;
                }
                if (frame.getStreamType() == StreamType.STDERR) {
                    stderrBuf.append(payload, 0, payload.length);
                } else {
                    stdoutBuf.append(payload, 0, payload.length);
                }
            }

            @Override
            public void onComplete() {
                latch.countDown();
            }

            @Override
            public void onError(Throwable throwable) {
                latch.countDown();
            }
        };

        AutoCloseable cancelReg = commandScope == null
                ? () -> {}
                : commandScope.registerCancelHook(() -> {
                    cancelledByScope.set(true);
                    killExecInContainer(execTag);
                    closeQuietly(callback);
                    latch.countDown();
                });

        boolean timedOut = false;
        try {
            dockerClient.execStartCmd(execCreated.getId()).exec(callback);
            boolean completed = latch.await(effectiveTimeout, TimeUnit.SECONDS);
            if (!completed) {
                timedOut = true;
                killExecInContainer(execTag);
                closeQuietly(callback);
            }
        } catch (InterruptedException ex) {
            Thread.currentThread().interrupt();
            killExecInContainer(execTag);
            closeQuietly(callback);
            throw new WakerException(ErrorCode.GRAPH_EXECUTION_CANCELLED, "Docker sandbox command interrupted", ex);
        } finally {
            closeQuietly(cancelReg);
            touch();
        }

        int exitCode = timedOut ? 124 : (cancelledByScope.get() ? 137 : inspectExitCode(execCreated.getId()));
        Utf8ByteTruncator.TruncationResult stdoutRes = stdoutBuf.toTruncatedResult();
        Utf8ByteTruncator.TruncationResult stderrRes = stderrBuf.toTruncatedResult();
        long durationMs = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - startNanos);

        return new SandboxCommandResult(
                exitCode,
                stdoutRes.text(),
                stderrRes.text(),
                timedOut,
                stdoutRes.truncated() || stderrRes.truncated(),
                durationMs);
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
            try {
                dockerClient.removeContainerCmd(containerId).withForce(true).exec();
                log.info("Removed sandbox container {} for workspace {}", containerId, workspaceId);
            } catch (Exception ex) {
                log.warn("Failed to remove sandbox container {}: {}", containerId, ex.getMessage());
            }
        }
    }

    private void killExecInContainer(String execTag) {
        try {
            ExecCreateCmdResponse killCmd = dockerClient
                    .execCreateCmd(containerId)
                    .withCmd("sh", "-c", buildKillCommand(execTag))
                    .exec();
            dockerClient.execStartCmd(killCmd.getId()).withDetach(true).exec(new ResultCallback.Adapter<>());
        } catch (Exception ex) {
            log.debug("Best-effort kill inside container {} failed: {}", containerId, ex.getMessage());
        }
    }

    private int inspectExitCode(String execId) {
        try {
            InspectExecResponse inspect = dockerClient.inspectExecCmd(execId).exec();
            Long code = inspect.getExitCodeLong();
            return code == null ? -1 : code.intValue();
        } catch (Exception ex) {
            log.warn("Failed to inspect docker exec exit code for {}: {}", execId, ex.getMessage());
            return -1;
        }
    }

    private static void closeQuietly(AutoCloseable closeable) {
        if (closeable == null) {
            return;
        }
        try {
            closeable.close();
        } catch (Exception ignored) {
            // Best-effort resource cleanup
        }
    }

    private static List<String> toEnvList(Map<String, String> env) {
        List<String> list = new ArrayList<>(env.size());
        for (Map.Entry<String, String> entry : env.entrySet()) {
            list.add(entry.getKey() + "=" + entry.getValue());
        }
        return list;
    }

    private static String sanitizeName(String workspaceId) {
        String cleaned = workspaceId.replaceAll("[^a-zA-Z0-9_.-]", "-");
        return cleaned.length() > 48 ? cleaned.substring(0, 48) : cleaned;
    }
}
