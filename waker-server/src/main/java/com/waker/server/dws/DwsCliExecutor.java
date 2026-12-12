package com.waker.server.dws;

import com.waker.common.error.ErrorCode;
import com.waker.common.error.WakerException;
import com.waker.sandbox.DwsUserProfileEnvProvider;
import com.waker.sandbox.EnvPolicy;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.concurrent.TimeUnit;

/**
 * Controlled subprocess executor for the DingTalk Workspace CLI ({@code dws}).
 *
 * <p>Always invokes {@code dws} directly via argument array (never through a shell) and isolates every call
 * to the employee's own {@code DWS_CONFIG_DIR} with a sanitized environment.
 */
public interface DwsCliExecutor {

    boolean isAvailable();

    CommandOutcome exec(String userId, List<String> args, Duration timeout);

    Process startLongRunning(String userId, List<String> args);

    record CommandOutcome(int exitCode, String stdout, String stderr, boolean timedOut) {
        public boolean isSuccess() {
            return !timedOut && exitCode == 0;
        }
    }

    /** Production {@link DwsCliExecutor} backed by OS processes with virtual-thread stream draining. */
    final class ProcessDwsCliExecutor implements DwsCliExecutor {

        private static final int MAX_CAPTURE_BYTES = 256 * 1024;
        private static final Duration DEFAULT_TIMEOUT = Duration.ofSeconds(30);

        private final DwsUserProfileEnvProvider envProvider;

        public ProcessDwsCliExecutor(DwsUserProfileEnvProvider envProvider) {
            this.envProvider = Objects.requireNonNull(envProvider, "envProvider must not be null");
        }

        @Override
        public boolean isAvailable() {
            return resolveDwsBinary().isPresent();
        }

        @Override
        public CommandOutcome exec(String userId, List<String> args, Duration timeout) {
            Process process = startLongRunning(userId, args);
            Duration effectiveTimeout =
                    (timeout == null || timeout.isNegative() || timeout.isZero()) ? DEFAULT_TIMEOUT : timeout;

            ByteArrayOutputStream stdoutBuf = new ByteArrayOutputStream();
            ByteArrayOutputStream stderrBuf = new ByteArrayOutputStream();
            Thread stdoutReader = Thread.startVirtualThread(() -> drainBounded(process.getInputStream(), stdoutBuf));
            Thread stderrReader = Thread.startVirtualThread(() -> drainBounded(process.getErrorStream(), stderrBuf));

            boolean timedOut = false;
            int exitCode = -1;
            try {
                boolean finished = process.waitFor(effectiveTimeout.toMillis(), TimeUnit.MILLISECONDS);
                if (!finished) {
                    timedOut = true;
                    terminateGracefullyThenForce(process);
                } else {
                    exitCode = process.exitValue();
                }
                stdoutReader.join(2000);
                stderrReader.join(2000);
            } catch (InterruptedException ex) {
                Thread.currentThread().interrupt();
                terminateGracefullyThenForce(process);
                throw new WakerException(ErrorCode.SANDBOX_EXECUTION_ERROR, "dws command interrupted", ex);
            }

            return new CommandOutcome(
                    timedOut ? 124 : exitCode,
                    stdoutBuf.toString(StandardCharsets.UTF_8),
                    stderrBuf.toString(StandardCharsets.UTF_8),
                    timedOut);
        }

        @Override
        public Process startLongRunning(String userId, List<String> args) {
            Path binary = resolveDwsBinary()
                    .orElseThrow(
                            () -> new WakerException(ErrorCode.SERVICE_UNAVAILABLE, "未检测到 dws 命令行工具，请先在服务器安装 dws"));
            Map<String, String> userEnv = envProvider.resolveEnv("dws-assistant", userId);
            if (userEnv.isEmpty()) {
                throw new WakerException(ErrorCode.FORBIDDEN, "当前账号无法使用个人 DWS 隔离目录");
            }

            List<String> command = new ArrayList<>(1 + (args == null ? 0 : args.size()));
            command.add(binary.toString());
            if (args != null) {
                command.addAll(args);
            }

            ProcessBuilder pb = new ProcessBuilder(command);
            pb.directory(envProvider.resolveUserConfigDir(userId).toFile());
            pb.environment().clear();
            List<String> extraPaths =
                    binary.getParent() != null ? List.of(binary.getParent().toString()) : List.of();
            pb.environment().putAll(EnvPolicy.sanitize(System.getenv(), userEnv, extraPaths));
            try {
                return pb.start();
            } catch (IOException ex) {
                throw new WakerException(ErrorCode.SANDBOX_EXECUTION_ERROR, "启动 dws 进程失败: " + ex.getMessage(), ex);
            }
        }

        public static Optional<Path> resolveDwsBinary() {
            for (String dir : List.of("/usr/local/bin", "/usr/bin", "/bin")) {
                Path candidate = Path.of(dir, "dws");
                if (Files.isExecutable(candidate)) {
                    return Optional.of(candidate);
                }
            }
            String userHome = System.getProperty("user.home");
            if (userHome != null && !userHome.isBlank()) {
                Path localDws = Path.of(userHome, ".local", "bin", "dws")
                        .toAbsolutePath()
                        .normalize();
                if (Files.isExecutable(localDws)) {
                    return Optional.of(localDws);
                }
            }
            return Optional.empty();
        }

        private static void drainBounded(InputStream in, ByteArrayOutputStream target) {
            byte[] buf = new byte[4096];
            int total = 0;
            try (InputStream stream = in) {
                int n;
                while ((n = stream.read(buf)) != -1) {
                    if (total < MAX_CAPTURE_BYTES) {
                        int toWrite = Math.min(n, MAX_CAPTURE_BYTES - total);
                        target.write(buf, 0, toWrite);
                        total += toWrite;
                    }
                }
            } catch (IOException ignored) {
                // Stream closed on process exit
            }
        }

        private static void terminateGracefullyThenForce(Process process) {
            if (process == null) {
                return;
            }
            process.destroy();
            try {
                if (!process.waitFor(3, TimeUnit.SECONDS)) {
                    process.toHandle().descendants().forEach(ProcessHandle::destroyForcibly);
                    process.destroyForcibly();
                }
            } catch (InterruptedException ex) {
                Thread.currentThread().interrupt();
                process.destroyForcibly();
            }
        }
    }
}
