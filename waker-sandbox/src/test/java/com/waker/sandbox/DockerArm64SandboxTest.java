package com.waker.sandbox;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.github.dockerjava.api.DockerClient;
import com.github.dockerjava.api.async.ResultCallback;
import com.github.dockerjava.api.command.CreateContainerCmd;
import com.github.dockerjava.api.command.CreateContainerResponse;
import com.github.dockerjava.api.command.ExecCreateCmd;
import com.github.dockerjava.api.command.ExecCreateCmdResponse;
import com.github.dockerjava.api.command.ExecStartCmd;
import com.github.dockerjava.api.command.InspectExecCmd;
import com.github.dockerjava.api.command.InspectExecResponse;
import com.github.dockerjava.api.command.RemoveContainerCmd;
import com.github.dockerjava.api.command.StartContainerCmd;
import com.github.dockerjava.api.model.AccessMode;
import com.github.dockerjava.api.model.Bind;
import com.github.dockerjava.api.model.Frame;
import com.github.dockerjava.api.model.HostConfig;
import com.github.dockerjava.api.model.StreamType;
import com.waker.common.error.ErrorCode;
import com.waker.common.error.WakerException;
import com.waker.common.json.JsonUtils;
import java.lang.reflect.Proxy;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class DockerArm64SandboxTest {

    @TempDir
    Path tempDir;

    @Test
    void shouldAutoDetectLinuxPlatformAcrossHostArchitectures() {
        assertEquals("linux/arm64", SandboxProperties.resolveLinuxPlatform("aarch64"));
        assertEquals("linux/arm64", SandboxProperties.resolveLinuxPlatform("arm64"));
        assertEquals("linux/amd64", SandboxProperties.resolveLinuxPlatform("amd64"));
        assertEquals("linux/amd64", SandboxProperties.resolveLinuxPlatform("x86_64"));
        assertEquals("linux/arm/v7", SandboxProperties.resolveLinuxPlatform("armv7l"));

        String expectedHost = SandboxProperties.detectHostLinuxPlatform();
        assertEquals(
                expectedHost,
                SandboxProperties.builder().platform("auto").build().platform());
        assertEquals(
                expectedHost, SandboxProperties.builder().platform("").build().platform());
        assertEquals(
                "linux/amd64",
                SandboxProperties.builder().platform("linux/amd64").build().platform());
    }

    @Test
    void shouldBuildArm64ContainerWithNotesMountAndFilteredEnv() throws Exception {
        Path workspaceDir = tempDir.resolve("ws-arm64");
        Path notesDir = tempDir.resolve("personal-notes");
        Files.createDirectories(notesDir);

        FakeDockerHarness harness = new FakeDockerHarness();
        SandboxProperties props = SandboxProperties.builder()
                .mode("docker")
                .image("ghcr.io/waker/sandbox-arm64:latest")
                .platform("linux/arm64")
                .memoryLimitBytes(1024L * 1024 * 1024)
                .cpuQuota(150_000L)
                .pidsLimit(64L)
                .networkMode("none")
                .defaultTimeoutSeconds(5)
                .maxTimeoutSeconds(20)
                .maxOutputBytes(32)
                .workspaceRoot(tempDir.toString())
                .notesHostDir(notesDir.toString())
                .notesContainerPath("/workspace/notes")
                .notesReadOnly(true)
                .build();

        DockerArm64Sandbox sandbox = new DockerArm64Sandbox("emp-arm64", workspaceDir, props, harness.client());
        assertTrue(sandbox.isAlive());
        assertEquals("container-1", sandbox.containerId());
        assertEquals("ghcr.io/waker/sandbox-arm64:latest", harness.createdImage);
        assertEquals("linux/arm64", harness.createdPlatform);
        assertEquals("waker-sandbox-emp-arm64", harness.createdName);
        assertEquals("/workspace", harness.createdWorkingDir);
        assertEquals(List.of("sleep", "infinity"), harness.createdCmd);

        assertNotNull(harness.createdHostConfig);
        assertEquals(1024L * 1024 * 1024, harness.createdHostConfig.getMemory());
        assertEquals(150_000L, harness.createdHostConfig.getCpuQuota());
        assertEquals(64L, harness.createdHostConfig.getPidsLimit());
        assertEquals("none", harness.createdHostConfig.getNetworkMode());
        assertEquals(Boolean.FALSE, harness.createdHostConfig.getPrivileged());
        assertEquals(Boolean.TRUE, harness.createdHostConfig.getAutoRemove());

        Bind[] binds = harness.createdHostConfig.getBinds();
        assertNotNull(binds);
        assertEquals(2, binds.length);
        assertEquals("/workspace", binds[0].getVolume().getPath());
        assertEquals(AccessMode.rw, binds[0].getAccessMode());
        assertEquals("/workspace/notes", binds[1].getVolume().getPath());
        assertEquals(AccessMode.ro, binds[1].getAccessMode());

        // Also verify rw notes bind builder helper
        SandboxProperties rwNotesProps = props.toBuilder().notesReadOnly(false).build();
        List<Bind> rwBinds = DockerArm64Sandbox.buildBinds(workspaceDir, rwNotesProps);
        assertEquals(AccessMode.rw, rwBinds.get(1).getAccessMode());

        // Missing notesHostDir is safely skipped
        SandboxProperties missingNotesProps = props.toBuilder()
                .notesHostDir(tempDir.resolve("missing-notes").toString())
                .build();
        assertEquals(
                1,
                DockerArm64Sandbox.buildBinds(workspaceDir, missingNotesProps).size());

        // Execute command with sensitive and safe env vars; verify UTF-8 truncation
        harness.nextExecFrames = List.of(
                new Frame(StreamType.STDOUT, "你好世界测试输出超过三十二字节".getBytes(StandardCharsets.UTF_8)),
                new Frame(StreamType.STDERR, "minor warning".getBytes(StandardCharsets.UTF_8)));
        harness.nextExitCode = 0;

        SandboxCommandResult result = sandbox.execute(
                "echo ok",
                5,
                Map.of(
                        "OPENAI_API_KEY", "sk-secret",
                        "DB_PASSWORD", "pwd123",
                        "LD_PRELOAD", "/tmp/evil.so",
                        "CUSTOM_SAFE_FLAG", "enabled"),
                null);

        assertTrue(result.isSuccess());
        assertTrue(result.truncated());
        assertFalse(result.stdout().contains("\uFFFD"));
        assertTrue(result.stdout().endsWith(Utf8ByteTruncator.TRUNCATION_NOTICE));
        assertEquals("minor warning", result.stderr());

        ExecRecord exec = harness.execRecords.get(0);
        assertEquals(List.of("sh", "-c", "echo ok"), exec.cmd);
        assertTrue(exec.env.contains("CUSTOM_SAFE_FLAG=enabled"));
        assertTrue(exec.env.stream().anyMatch(e -> e.startsWith("WAKER_EXEC_TAG=wakerexec_")));
        assertFalse(exec.env.stream().anyMatch(e -> e.startsWith("OPENAI_API_KEY=")));
        assertFalse(exec.env.stream().anyMatch(e -> e.startsWith("DB_PASSWORD=")));
        assertFalse(exec.env.stream().anyMatch(e -> e.startsWith("LD_PRELOAD=")));

        // Destroy removes container
        sandbox.destroy();
        assertFalse(sandbox.isAlive());
        assertEquals(1, harness.removedContainers.size());
        assertEquals("container-1", harness.removedContainers.get(0));
    }

    @Test
    void shouldKillTimedOutAndCancelledExecInsideDockerContainer() throws Exception {
        Path workspaceDir = tempDir.resolve("ws-timeout");
        FakeDockerHarness harness = new FakeDockerHarness();
        SandboxProperties props = SandboxProperties.builder()
                .mode("docker")
                .defaultTimeoutSeconds(1)
                .maxTimeoutSeconds(5)
                .workspaceRoot(tempDir.toString())
                .build();

        DockerArm64Sandbox sandbox = new DockerArm64Sandbox("emp-timeout", workspaceDir, props, harness.client());
        harness.hangNextExec = true;

        SandboxCommandResult timedOut = sandbox.execute("sleep 30", 1, Map.of(), null);
        assertTrue(timedOut.timedOut());
        assertEquals(124, timedOut.exitCode());
        assertFalse(timedOut.isSuccess());

        // Expect a second exec creating the kill command referencing WAKER_EXEC_TAG
        assertEquals(2, harness.execRecords.size());
        ExecRecord killExec = harness.execRecords.get(1);
        String killCmdText = String.join(" ", killExec.cmd);
        assertTrue(killCmdText.contains("pkill -9 -f 'wakerexec_"));
        assertTrue(killCmdText.contains("/proc/[0-9]*"));

        // Verify CommandScope cancellation during execution and pre-execution
        CommandScope preCancelled = new CommandScope("run-pre");
        preCancelled.cancelAll();
        WakerException cancelledEx =
                assertThrows(WakerException.class, () -> sandbox.execute("echo hi", 5, Map.of(), preCancelled));
        assertEquals(ErrorCode.GRAPH_EXECUTION_CANCELLED, cancelledEx.errorCode());

        CommandScope runtimeScope = new CommandScope("run-live");
        harness.hangNextExec = true;
        harness.execRecords.clear();
        try (ExecutorService executor = Executors.newVirtualThreadPerTaskExecutor()) {
            Future<SandboxCommandResult> future =
                    executor.submit(() -> sandbox.execute("sleep 10", 5, Map.of(), runtimeScope));
            Thread.sleep(150);
            runtimeScope.cancelAll();
            SandboxCommandResult res = future.get();
            assertFalse(res.isSuccess());
            assertTrue(harness.execRecords.stream()
                    .anyMatch(rec -> String.join(" ", rec.cmd).contains("wakerexec_")));
        }

        sandbox.destroy();
    }

    private record ExecRecord(List<String> cmd, List<String> env, String workingDir) {}

    private static final class FakeDockerHarness {
        final AtomicInteger execCounter = new AtomicInteger(0);
        final CopyOnWriteArrayList<ExecRecord> execRecords = new CopyOnWriteArrayList<>();
        final CopyOnWriteArrayList<String> removedContainers = new CopyOnWriteArrayList<>();
        final java.util.concurrent.ConcurrentHashMap<String, Boolean> killExecIds =
                new java.util.concurrent.ConcurrentHashMap<>();

        String createdImage;
        String createdPlatform;
        String createdName;
        String createdWorkingDir;
        List<String> createdCmd;
        HostConfig createdHostConfig;

        List<Frame> nextExecFrames = List.of();
        int nextExitCode = 0;
        volatile boolean hangNextExec = false;

        DockerClient client() {
            return (DockerClient) Proxy.newProxyInstance(
                    DockerClient.class.getClassLoader(), new Class<?>[] {DockerClient.class}, (proxy, method, args) -> {
                        return switch (method.getName()) {
                            case "createContainerCmd" -> createContainerCmd((String) args[0]);
                            case "startContainerCmd" -> startContainerCmd();
                            case "execCreateCmd" -> execCreateCmd();
                            case "execStartCmd" -> execStartCmd((String) args[0]);
                            case "inspectExecCmd" -> inspectExecCmd((String) args[0]);
                            case "removeContainerCmd" -> removeContainerCmd((String) args[0]);
                            case "close" -> null;
                            default -> throw new UnsupportedOperationException(
                                    "Unexpected DockerClient call: " + method);
                        };
                    });
        }

        private CreateContainerCmd createContainerCmd(String image) {
            this.createdImage = image;
            final List<String> envHolder = new ArrayList<>();
            return (CreateContainerCmd) Proxy.newProxyInstance(
                    CreateContainerCmd.class.getClassLoader(),
                    new Class<?>[] {CreateContainerCmd.class},
                    (proxy, method, args) -> switch (method.getName()) {
                        case "withName" -> {
                            this.createdName = (String) args[0];
                            yield proxy;
                        }
                        case "withPlatform" -> {
                            this.createdPlatform = (String) args[0];
                            yield proxy;
                        }
                        case "withWorkingDir" -> {
                            this.createdWorkingDir = (String) args[0];
                            yield proxy;
                        }
                        case "withCmd" -> {
                            if (args[0] instanceof String[] arr) {
                                this.createdCmd = Arrays.asList(arr);
                            } else if (args[0] instanceof List<?> list) {
                                this.createdCmd =
                                        list.stream().map(Object::toString).toList();
                            }
                            yield proxy;
                        }
                        case "withHostConfig" -> {
                            this.createdHostConfig = (HostConfig) args[0];
                            yield proxy;
                        }
                        case "withEnv" -> {
                            if (args[0] instanceof List<?> list) {
                                list.forEach(item -> envHolder.add(item.toString()));
                            }
                            yield proxy;
                        }
                        case "exec" -> {
                            CreateContainerResponse resp = new CreateContainerResponse();
                            resp.setId("container-1");
                            yield resp;
                        }
                        default -> proxy;
                    });
        }

        private StartContainerCmd startContainerCmd() {
            return (StartContainerCmd) Proxy.newProxyInstance(
                    StartContainerCmd.class.getClassLoader(),
                    new Class<?>[] {StartContainerCmd.class},
                    (proxy, method, args) -> "exec".equals(method.getName()) ? null : proxy);
        }

        private ExecCreateCmd execCreateCmd() {
            final List<String> cmdHolder = new ArrayList<>();
            final List<String> envHolder = new ArrayList<>();
            final String[] wdHolder = new String[1];
            return (ExecCreateCmd) Proxy.newProxyInstance(
                    ExecCreateCmd.class.getClassLoader(),
                    new Class<?>[] {ExecCreateCmd.class},
                    (proxy, method, args) -> {
                        switch (method.getName()) {
                            case "withCmd" -> cmdHolder.addAll(Arrays.asList((String[]) args[0]));
                            case "withEnv" -> {
                                @SuppressWarnings("unchecked")
                                List<String> envList = (List<String>) args[0];
                                envHolder.addAll(envList);
                            }
                            case "withWorkingDir" -> wdHolder[0] = (String) args[0];
                            case "exec" -> {
                                String id = "exec-" + execCounter.incrementAndGet();
                                List<String> cmdCopy = List.copyOf(cmdHolder);
                                boolean isKill = String.join(" ", cmdCopy).contains("pkill -9 -f 'wakerexec_");
                                killExecIds.put(id, isKill);
                                execRecords.add(new ExecRecord(cmdCopy, List.copyOf(envHolder), wdHolder[0]));
                                return JsonUtils.fromJson("{\"Id\":\"" + id + "\"}", ExecCreateCmdResponse.class);
                            }
                            default -> {}
                        }
                        return proxy;
                    });
        }

        private ExecStartCmd execStartCmd(String execId) {
            return (ExecStartCmd) Proxy.newProxyInstance(
                    ExecStartCmd.class.getClassLoader(), new Class<?>[] {ExecStartCmd.class}, (proxy, method, args) -> {
                        if ("exec".equals(method.getName())) {
                            @SuppressWarnings("unchecked")
                            ResultCallback<Frame> callback = (ResultCallback<Frame>) args[0];
                            if (hangNextExec && !Boolean.TRUE.equals(killExecIds.get(execId))) {
                                // Leave latch open until timeout or external kill triggers
                                hangNextExec = false;
                                return callback;
                            }
                            for (Frame frame : nextExecFrames) {
                                callback.onNext(frame);
                            }
                            callback.onComplete();
                            return callback;
                        }
                        return proxy;
                    });
        }

        private InspectExecCmd inspectExecCmd(String execId) {
            return (InspectExecCmd) Proxy.newProxyInstance(
                    InspectExecCmd.class.getClassLoader(),
                    new Class<?>[] {InspectExecCmd.class},
                    (proxy, method, args) -> {
                        if ("exec".equals(method.getName())) {
                            return JsonUtils.fromJson(
                                    "{\"Id\":\"" + execId + "\",\"ExitCode\":" + nextExitCode + "}",
                                    InspectExecResponse.class);
                        }
                        return proxy;
                    });
        }

        private RemoveContainerCmd removeContainerCmd(String containerId) {
            return (RemoveContainerCmd) Proxy.newProxyInstance(
                    RemoveContainerCmd.class.getClassLoader(),
                    new Class<?>[] {RemoveContainerCmd.class},
                    (proxy, method, args) -> {
                        if ("exec".equals(method.getName())) {
                            removedContainers.add(containerId);
                            return null;
                        }
                        return proxy;
                    });
        }
    }
}
