package com.waker.sandbox;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.waker.common.error.ErrorCode;
import com.waker.common.error.WakerException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.Callable;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class LocalProcessSandboxAndLifecycleTest {

    @TempDir
    Path tempDir;

    @Test
    void shouldFilterSensitiveAndDangerousEnvVars() {
        Map<String, String> hostEnv = Map.of(
                "OPENAI_API_KEY", "sk-secret",
                "GEMINI_API_KEY", "gm-secret",
                "LITELLM_MASTER_KEY", "sk-litellm",
                "DINGTALK_APP_SECRET", "dt-secret",
                "DB_PASSWORD", "pwd123",
                "TZ", "UTC");
        Map<String, String> requested = Map.of(
                "CUSTOM_TOKEN", "tok-1",
                "JWT_SIGNING_KEY", "jwt-secret",
                "LD_PRELOAD", "/tmp/evil.so",
                "BASH_ENV", "/tmp/evil.sh",
                "PATH", "/tmp/hijack",
                "SAFE_FLAG", "enabled");

        Map<String, String> sanitized = EnvPolicy.sanitize(hostEnv, requested);

        assertEquals("UTC", sanitized.get("TZ"));
        assertEquals("enabled", sanitized.get("SAFE_FLAG"));
        assertEquals("1", sanitized.get("WAKER_SANDBOX"));
        assertNotEquals("/tmp/hijack", sanitized.get("PATH"));
        assertFalse(sanitized.containsKey("OPENAI_API_KEY"));
        assertFalse(sanitized.containsKey("GEMINI_API_KEY"));
        assertFalse(sanitized.containsKey("LITELLM_MASTER_KEY"));
        assertFalse(sanitized.containsKey("DINGTALK_APP_SECRET"));
        assertFalse(sanitized.containsKey("DB_PASSWORD"));
        assertFalse(sanitized.containsKey("CUSTOM_TOKEN"));
        assertFalse(sanitized.containsKey("JWT_SIGNING_KEY"));
        assertFalse(sanitized.containsKey("LD_PRELOAD"));
        assertFalse(sanitized.containsKey("BASH_ENV"));
    }

    @Test
    void shouldTruncateAtUtf8CodepointBoundaryWithoutCorruption() {
        // 3-byte CJK chars: 10 bytes must keep exactly 3 chars (9 bytes).
        String cjk = "你好世界测试";
        Utf8ByteTruncator.TruncationResult cjkResult = Utf8ByteTruncator.truncate(cjk, 10);
        assertTrue(cjkResult.truncated());
        assertTrue(cjkResult.text().startsWith("你好世"));
        assertFalse(cjkResult.text().contains("\uFFFD"));
        assertTrue(cjkResult.text().endsWith(Utf8ByteTruncator.TRUNCATION_NOTICE));
        assertEquals(cjk.getBytes(StandardCharsets.UTF_8).length, cjkResult.originalBytes());

        // 4-byte emoji boundary: "A🚀B" is 1 + 4 + 1 = 6 bytes; budget=3 must keep only "A".
        String emoji = "A\uD83D\uDE80B";
        Utf8ByteTruncator.TruncationResult emojiResult = Utf8ByteTruncator.truncate(emoji, 3);
        assertTrue(emojiResult.truncated());
        assertEquals("A" + Utf8ByteTruncator.TRUNCATION_NOTICE, emojiResult.text());
        assertFalse(emojiResult.text().contains("\uFFFD"));

        // Exact fit does not truncate
        Utf8ByteTruncator.TruncationResult exact = Utf8ByteTruncator.truncate("你好", 6);
        assertFalse(exact.truncated());
        assertEquals("你好", exact.text());

        // Zero budget truncates safely
        Utf8ByteTruncator.TruncationResult zero = Utf8ByteTruncator.truncate("abc", 0);
        assertTrue(zero.truncated());
        assertEquals("", zero.text());
    }

    @Test
    void shouldExecuteCommandKillProcessTreeOnTimeoutAndImplementSandboxRunner() throws Exception {
        SandboxProperties props = SandboxProperties.builder()
                .mode("local")
                .defaultTimeoutSeconds(2)
                .maxTimeoutSeconds(5)
                .maxOutputBytes(64)
                .idleTtlSeconds(60)
                .workspaceRoot(tempDir.toString())
                .build();

        try (SandboxManager manager = new SandboxManager(props);
                SandboxClientLease lease = manager.acquire("ws-local-1")) {
            Sandbox sandbox = lease.sandbox();
            assertEquals("ws-local-1", sandbox.workspaceId());
            assertEquals("ws-local-1", sandbox.threadId());

            SandboxCommandResult ok = sandbox.execute(
                    "echo hello-sandbox && test -z \"${OPENAI_API_KEY:-}\" && echo $MY_VAR",
                    5,
                    Map.of("MY_VAR", "42", "OPENAI_API_KEY", "should-be-filtered"),
                    null);
            assertTrue(ok.isSuccess());
            assertEquals("hello-sandbox\n42", ok.stdout().trim());

            // Multi-byte UTF-8 large output truncation
            SandboxCommandResult big = sandbox.execute("printf '你好%.0s' {1..30}");
            assertTrue(big.truncated());
            assertFalse(big.stdout().contains("\uFFFD"));
            assertTrue(big.stdout().endsWith(Utf8ByteTruncator.TRUNCATION_NOTICE));

            // Spawn child process that inherits stdout and sleep; timeout must kill the entire process tree cleanly
            Path pidFile = sandbox.workspaceDir().resolve("child.pid");
            SandboxCommandResult timedOut = sandbox.execute("sleep 30 & echo $! > child.pid; wait", 1, Map.of(), null);
            assertTrue(timedOut.timedOut());
            assertEquals(124, timedOut.exitCode());
            assertTrue(timedOut.durationMs() < 4500);
            if (Files.exists(pidFile)) {
                long childPid = Long.parseLong(Files.readString(pidFile).trim());
                assertFalse(
                        ProcessHandle.of(childPid).map(ProcessHandle::isAlive).orElse(false),
                        "Background child process should have been killed on timeout");
            }

            // Verify SandboxRunner compatibility contract directly on SandboxManager
            SandboxRunner runner = manager;
            SandboxRunner.ExecResult runnerRes = runner.execute("ws-runner", "pwd", Duration.ofMillis(500));
            assertEquals(0, runnerRes.exitCode());
            assertFalse(runnerRes.timedOut());
            assertTrue(runnerRes.stdout().trim().endsWith("ws-runner"));

            SandboxRunner.ExecResult runnerTimeout = runner.execute("ws-runner", "sleep 5", Duration.ofSeconds(1));
            assertTrue(runnerTimeout.timedOut());
            assertEquals(124, runnerTimeout.exitCode());

            // Invalid workspaceId traversal protection
            WakerException badWs = assertThrows(WakerException.class, () -> manager.acquire("../escape"));
            assertEquals(ErrorCode.PATH_TRAVERSAL_DENIED, badWs.errorCode());
        }
    }

    @Test
    void shouldCascadeCancelWhenCommandScopeCancelled() throws Exception {
        SandboxProperties props = SandboxProperties.builder()
                .mode("local")
                .defaultTimeoutSeconds(10)
                .maxTimeoutSeconds(20)
                .maxOutputBytes(1024)
                .workspaceRoot(tempDir.toString())
                .build();

        CommandScope scope = new CommandScope("run-cancel-1");
        try (SandboxManager manager = new SandboxManager(props);
                SandboxClientLease lease = manager.acquire("ws-cancel", scope);
                ExecutorService exec = Executors.newVirtualThreadPerTaskExecutor()) {
            Future<SandboxCommandResult> future =
                    exec.submit(() -> lease.sandbox().execute("sleep 15", 15, Map.of(), scope));
            Thread.sleep(200);
            scope.cancelAll();
            SandboxCommandResult result = future.get(5, TimeUnit.SECONDS);
            assertFalse(result.isSuccess());
            assertTrue(result.durationMs() < 4000);
        }
    }

    @Test
    void shouldSerializeVirtualThreadsInAcquireSerializerAndFileOperationLock() throws Exception {
        SandboxProperties props = SandboxProperties.builder()
                .mode("local")
                .idleTtlSeconds(30)
                .workspaceRoot(tempDir.toString())
                .build();

        AtomicInteger creations = new AtomicInteger(0);
        try (SandboxManager manager = new SandboxManager(props, (wid, dir) -> {
                    creations.incrementAndGet();
                    return new LocalProcessSandbox(wid, dir, props);
                });
                ExecutorService exec = Executors.newVirtualThreadPerTaskExecutor()) {
            int threads = 24;
            CountDownLatch ready = new CountDownLatch(threads);
            CountDownLatch startGate = new CountDownLatch(1);
            List<Callable<Path>> tasks = new ArrayList<>();
            for (int i = 0; i < threads; i++) {
                tasks.add(() -> {
                    ready.countDown();
                    startGate.await();
                    try (SandboxClientLease lease = manager.acquire("same-ws")) {
                        return lease.sandbox().workspaceDir();
                    }
                });
            }

            List<Future<Path>> futures = new ArrayList<>();
            for (Callable<Path> task : tasks) {
                futures.add(exec.submit(task));
            }
            ready.await(5, TimeUnit.SECONDS);
            startGate.countDown();

            for (Future<Path> f : futures) {
                assertTrue(f.get(5, TimeUnit.SECONDS).endsWith("same-ws"));
            }
            assertEquals(1, creations.get());
            assertEquals(1, manager.activeCount());
            assertEquals(0, manager.acquireSerializer().activeLockCount());

            // Virtual thread concurrency race check on FileOperationLock
            Path counterFile = tempDir.resolve("counter.txt");
            Files.writeString(counterFile, "0", StandardCharsets.UTF_8);
            FileOperationLock fileLock = manager.fileOperationLock();
            int writers = 20;
            CountDownLatch writeStart = new CountDownLatch(1);
            List<Future<Void>> writeFutures = new ArrayList<>();
            for (int i = 0; i < writers; i++) {
                writeFutures.add(exec.submit(() -> {
                    writeStart.await();
                    fileLock.runWithLock(counterFile, () -> {
                        try {
                            int val = Integer.parseInt(
                                    Files.readString(counterFile).trim());
                            Thread.sleep(5);
                            Files.writeString(counterFile, String.valueOf(val + 1), StandardCharsets.UTF_8);
                        } catch (Exception ex) {
                            throw new RuntimeException(ex);
                        }
                    });
                    return null;
                }));
            }
            writeStart.countDown();
            for (Future<Void> wf : writeFutures) {
                wf.get(10, TimeUnit.SECONDS);
            }
            assertEquals(String.valueOf(writers), Files.readString(counterFile).trim());
            assertEquals(0, fileLock.activeLockCount());

            int evicted = manager.evictIdleSandboxes(Instant.now().plusSeconds(60));
            assertEquals(1, evicted);
            assertEquals(0, manager.activeCount());
        }
    }
}
