package com.waker.server.lark;

import com.fasterxml.jackson.core.type.TypeReference;
import com.waker.common.error.ErrorCode;
import com.waker.common.error.WakerException;
import com.waker.common.json.JsonUtils;
import com.waker.sandbox.EnvPolicy;
import com.waker.server.channel.ChannelsProperties;
import com.waker.storage.channel.ChannelRuntimeConfigRecord;
import com.waker.storage.channel.ChannelRuntimeConfigRepository;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.PosixFilePermission;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.EnumSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.locks.ReentrantLock;
import java.util.regex.Pattern;
import java.util.stream.Stream;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * Controlled subprocess executor for the personal Feishu/Lark CLI ({@code lark-cli}).
 *
 * <p>Invokes {@code lark-cli} directly via argument array (never through a shell), isolates every employee
 * under {@code <profilesRoot>/<userId>} via {@code HOME} and {@code LARK_CLI_CONFIG_DIR}, and automatically
 * reuses Feishu channel {@code app_id} / {@code app_secret} when configured.
 */
public interface LarkCliExecutor {

    boolean detectBinaryInstalled();

    boolean isFeishuAppConfigured();

    default boolean isProfileAppConfigured(String userId) {
        return isFeishuAppConfigured();
    }

    default String getProfileConfiguredAppId(String userId) {
        return "";
    }

    Path resolveUserProfileDir(String userId);

    Path peekUserProfileDir(String userId);

    boolean hasProfileFiles(String userId);

    boolean clearUserProfileDir(String userId);

    CommandOutcome runCommand(String userId, List<String> args, Duration timeout);

    Process startLoginProcess(String userId, List<String> args);

    record CommandOutcome(int exitCode, String stdout, String stderr, boolean timedOut) {
        public boolean isSuccess() {
            return !timedOut && exitCode == 0;
        }
    }

    record FeishuAppCredentials(String appId, String appSecret) {
        public boolean isConfigured() {
            return appId != null && !appId.isBlank() && appSecret != null && !appSecret.isBlank();
        }
    }

    /** Production {@link LarkCliExecutor} backed by OS processes with virtual-thread stream draining. */
    final class ProcessLarkCliExecutor implements LarkCliExecutor {

        public static final String ENV_WAKER_LARK_BIN = "WAKER_LARK_BIN";
        public static final String ENV_LARK_CLI_CONFIG_DIR = "LARK_CLI_CONFIG_DIR";
        public static final String DEFAULT_BINARY_NAME = "lark-cli";

        private static final Logger log = LoggerFactory.getLogger(ProcessLarkCliExecutor.class);
        private static final int MAX_CAPTURE_BYTES = 256 * 1024;
        private static final Duration DEFAULT_TIMEOUT = Duration.ofSeconds(30);
        private static final Pattern SAFE_USER_ID_PATTERN = Pattern.compile("^[A-Za-z0-9._-]{1,96}$");
        private static final Set<String> NON_PERSONAL_USER_IDS = Set.of("system", "anonymous", "guest");
        private static final TypeReference<Map<String, Object>> MAP_TYPE = new TypeReference<>() {};

        private final String configuredBinary;
        private final Path profilesRoot;
        private final ChannelRuntimeConfigRepository runtimeConfigRepository;
        private final ChannelsProperties channelsProperties;
        private final ReentrantLock profileConfigLock = new ReentrantLock();

        public ProcessLarkCliExecutor(
                String configuredBinary,
                Path profilesRoot,
                ChannelRuntimeConfigRepository runtimeConfigRepository,
                ChannelsProperties channelsProperties) {
            this.configuredBinary = (configuredBinary == null || configuredBinary.isBlank())
                    ? DEFAULT_BINARY_NAME
                    : configuredBinary.trim();
            this.profilesRoot = Objects.requireNonNull(profilesRoot, "profilesRoot must not be null")
                    .toAbsolutePath()
                    .normalize();
            this.runtimeConfigRepository = runtimeConfigRepository;
            this.channelsProperties = channelsProperties == null ? ChannelsProperties.defaults() : channelsProperties;
        }

        @Override
        public boolean detectBinaryInstalled() {
            return resolveLarkBinary(configuredBinary).isPresent();
        }

        @Override
        public boolean isFeishuAppConfigured() {
            return resolveFeishuAppCredentials().isConfigured();
        }

        @Override
        public boolean isProfileAppConfigured(String userId) {
            return !getProfileConfiguredAppId(userId).isEmpty();
        }

        @Override
        public String getProfileConfiguredAppId(String userId) {
            if (!isPersonalUserId(userId)) {
                return "";
            }
            Path configFile = peekUserProfileDir(userId).resolve(".lark-cli").resolve("config.json");
            return readConfiguredAppId(configFile);
        }

        public FeishuAppCredentials resolveFeishuAppCredentials() {
            String appId = "";
            String appSecret = "";
            if (channelsProperties != null && channelsProperties.feishu() != null) {
                appId = channelsProperties.feishu().appId();
                appSecret = channelsProperties.feishu().appSecret();
            }
            if (runtimeConfigRepository != null) {
                try {
                    Optional<ChannelRuntimeConfigRecord> rec = runtimeConfigRepository.findByProvider("feishu");
                    if (rec.isPresent()
                            && rec.get().configJson() != null
                            && !rec.get().configJson().isBlank()) {
                        Map<String, Object> parsed =
                                JsonUtils.fromJson(rec.get().configJson(), MAP_TYPE);
                        if (parsed != null) {
                            String dbAppId = stringVal(parsed.get("app_id"));
                            String dbAppSecret = stringVal(parsed.get("app_secret"));
                            if (!dbAppId.isEmpty()) {
                                appId = dbAppId;
                            }
                            if (!dbAppSecret.isEmpty()) {
                                appSecret = dbAppSecret;
                            }
                        }
                    }
                } catch (Exception ex) {
                    log.debug("Failed to read feishu runtime config for lark-cli reuse: {}", ex.getMessage());
                }
            }
            return new FeishuAppCredentials(appId, appSecret);
        }

        @Override
        public Path resolveUserProfileDir(String userId) {
            String safeUserId = validateUserId(userId);
            Path userDir = profilesRoot.resolve(safeUserId).normalize();
            if (!userDir.startsWith(profilesRoot) || userDir.equals(profilesRoot)) {
                throw new WakerException(ErrorCode.PATH_TRAVERSAL_DENIED, "Invalid userId for Lark profile directory");
            }
            ensureOwnerOnlyDirectory(profilesRoot);
            ensureOwnerOnlyDirectory(userDir);
            Path configDir = userDir.resolve(".lark-cli");
            ensureOwnerOnlyDirectory(configDir);
            syncFeishuAppConfig(userDir, configDir);
            return userDir;
        }

        @Override
        public Path peekUserProfileDir(String userId) {
            String safeUserId = validateUserId(userId);
            Path userDir = profilesRoot.resolve(safeUserId).normalize();
            if (!userDir.startsWith(profilesRoot) || userDir.equals(profilesRoot)) {
                throw new WakerException(ErrorCode.PATH_TRAVERSAL_DENIED, "Invalid userId for Lark profile directory");
            }
            return userDir;
        }

        @Override
        public boolean hasProfileFiles(String userId) {
            if (!isPersonalUserId(userId)) {
                return false;
            }
            Path userDir = peekUserProfileDir(userId);
            if (!Files.isDirectory(userDir)) {
                return false;
            }
            Path configDir = userDir.resolve(".lark-cli");
            if (Files.isDirectory(configDir) && hasAnyFile(configDir)) {
                return true;
            }
            return hasAnyFile(userDir);
        }

        @Override
        public boolean clearUserProfileDir(String userId) {
            Path userDir = peekUserProfileDir(userId);
            if (!Files.exists(userDir)) {
                return false;
            }
            try (Stream<Path> walk = Files.walk(userDir)) {
                List<Path> paths = walk.sorted(Comparator.reverseOrder()).toList();
                for (Path p : paths) {
                    Files.deleteIfExists(p);
                }
                return true;
            } catch (IOException ex) {
                log.warn("Failed to clear Lark profile directory for userId={}: {}", userId, ex.getMessage());
                throw new WakerException(ErrorCode.SANDBOX_EXECUTION_ERROR, "清理个人飞书配置目录失败: " + ex.getMessage(), ex);
            }
        }

        @Override
        public CommandOutcome runCommand(String userId, List<String> args, Duration timeout) {
            Process process = startLoginProcess(userId, args);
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
                throw new WakerException(ErrorCode.SANDBOX_EXECUTION_ERROR, "lark-cli command interrupted", ex);
            }

            return new CommandOutcome(
                    timedOut ? 124 : exitCode,
                    stdoutBuf.toString(StandardCharsets.UTF_8),
                    stderrBuf.toString(StandardCharsets.UTF_8),
                    timedOut);
        }

        @Override
        public Process startLoginProcess(String userId, List<String> args) {
            Path binary = resolveLarkBinary(configuredBinary)
                    .orElseThrow(() -> new WakerException(
                            ErrorCode.SERVICE_UNAVAILABLE, "未检测到 lark-cli 命令行工具，请先安装并配置 WAKER_LARK_BIN"));
            Path userDir = resolveUserProfileDir(userId);
            Path configDir = userDir.resolve(".lark-cli");
            return startRawProcess(binary, userDir, configDir, args, resolveFeishuAppCredentials());
        }

        private Process startRawProcess(
                Path binary, Path userDir, Path configDir, List<String> args, FeishuAppCredentials creds) {
            List<String> command = new ArrayList<>(1 + (args == null ? 0 : args.size()));
            command.add(binary.toString());
            if (args != null) {
                command.addAll(args);
            }

            Map<String, String> userEnv = new LinkedHashMap<>();
            userEnv.put("HOME", userDir.toString());
            userEnv.put(ENV_LARK_CLI_CONFIG_DIR, configDir.toString());
            userEnv.put("XDG_CONFIG_HOME", userDir.resolve(".config").toString());
            if (creds != null && creds.isConfigured()) {
                userEnv.put("LARK_APP_ID", creds.appId());
                userEnv.put("LARK_APP_SECRET", creds.appSecret());
                userEnv.put("FEISHU_APP_ID", creds.appId());
                userEnv.put("FEISHU_APP_SECRET", creds.appSecret());
            }

            ProcessBuilder pb = new ProcessBuilder(command);
            pb.directory(userDir.toFile());
            pb.environment().clear();
            List<String> extraPaths =
                    binary.getParent() != null ? List.of(binary.getParent().toString()) : List.of();
            pb.environment().putAll(EnvPolicy.sanitize(System.getenv(), userEnv, extraPaths));
            try {
                return pb.start();
            } catch (IOException ex) {
                throw new WakerException(ErrorCode.SANDBOX_EXECUTION_ERROR, "启动 lark-cli 进程失败: " + ex.getMessage(), ex);
            }
        }

        private void syncFeishuAppConfig(Path userDir, Path configDir) {
            FeishuAppCredentials creds = resolveFeishuAppCredentials();
            if (!creds.isConfigured()) {
                return;
            }
            Path configFile = configDir.resolve("config.json");
            profileConfigLock.lock();
            try {
                String existingAppId = readConfiguredAppId(configFile);
                if (creds.appId().equals(existingAppId) && Files.isRegularFile(configFile)) {
                    // Already configured with the same appId via official lark-cli config init
                    return;
                }

                Optional<Path> binaryOpt = resolveLarkBinary(configuredBinary);
                if (binaryOpt.isPresent()) {
                    // Use official non-interactive `lark-cli config init --app-id ... --app-secret-stdin --brand
                    // feishu`
                    // so lark-cli writes its native schema and encrypted secret storage cleanly.
                    List<String> initArgs = List.of(
                            "config", "init", "--app-id", creds.appId(), "--app-secret-stdin", "--brand", "feishu");
                    Process proc = startRawProcess(binaryOpt.get(), userDir, configDir, initArgs, creds);
                    try (OutputStream stdin = proc.getOutputStream()) {
                        stdin.write((creds.appSecret() + "\n").getBytes(StandardCharsets.UTF_8));
                        stdin.flush();
                    } catch (IOException ignored) {
                        // Process may exit early
                    }
                    ByteArrayOutputStream outBuf = new ByteArrayOutputStream();
                    ByteArrayOutputStream errBuf = new ByteArrayOutputStream();
                    Thread outReader = Thread.startVirtualThread(() -> drainBounded(proc.getInputStream(), outBuf));
                    Thread errReader = Thread.startVirtualThread(() -> drainBounded(proc.getErrorStream(), errBuf));
                    try {
                        boolean finished = proc.waitFor(15, TimeUnit.SECONDS);
                        if (!finished) {
                            terminateGracefullyThenForce(proc);
                        }
                        outReader.join(2000);
                        errReader.join(2000);
                    } catch (InterruptedException ex) {
                        Thread.currentThread().interrupt();
                        terminateGracefullyThenForce(proc);
                    }
                    if (!readConfiguredAppId(configFile).isEmpty()) {
                        return;
                    }
                    log.debug(
                            "lark-cli config init did not produce config.json in {} (exit={}), falling back to file seed",
                            configDir,
                            proc.isAlive() ? -1 : proc.exitValue());
                }

                // Fallback for test / non-CLI environments: write camelCase schema matching lark-cli config.json
                Map<String, Object> payload = new LinkedHashMap<>();
                if (Files.isRegularFile(configFile)) {
                    try {
                        String existingRaw = Files.readString(configFile, StandardCharsets.UTF_8);
                        if (existingRaw != null && !existingRaw.isBlank()) {
                            Map<String, Object> existing = JsonUtils.fromJson(existingRaw, MAP_TYPE);
                            if (existing != null) {
                                payload.putAll(existing);
                            }
                        }
                    } catch (Exception ex) {
                        log.debug(
                                "Skipping Feishu credential sync for non-JSON config {}: {}",
                                configFile,
                                ex.getMessage());
                        return;
                    }
                }
                payload.put("appId", creds.appId());
                payload.put("appSecret", creds.appSecret());
                payload.remove("app_id");
                payload.remove("app_secret");
                if (stringVal(payload.get("brand")).isEmpty()) {
                    payload.put("brand", "feishu");
                }
                Files.writeString(configFile, JsonUtils.toJson(payload), StandardCharsets.UTF_8);
                try {
                    Files.setPosixFilePermissions(
                            configFile, EnumSet.of(PosixFilePermission.OWNER_READ, PosixFilePermission.OWNER_WRITE));
                } catch (UnsupportedOperationException | IOException ignored) {
                    // Best-effort POSIX permission hardening
                }
            } catch (IOException ex) {
                log.debug("Failed to sync lark-cli config.json in {}: {}", configDir, ex.getMessage());
            } finally {
                profileConfigLock.unlock();
            }
        }

        private static String readConfiguredAppId(Path configFile) {
            if (configFile == null || !Files.isRegularFile(configFile)) {
                return "";
            }
            try {
                String raw = Files.readString(configFile, StandardCharsets.UTF_8);
                if (raw == null || raw.isBlank()) {
                    return "";
                }
                Map<String, Object> parsed = JsonUtils.fromJson(raw, MAP_TYPE);
                if (parsed == null) {
                    return "";
                }
                String appId = stringVal(parsed.get("appId"));
                if (!appId.isEmpty()) {
                    return appId;
                }
                String legacyAppId = stringVal(parsed.get("app_id"));
                if (!legacyAppId.isEmpty()) {
                    return legacyAppId;
                }
                Object appsObj = parsed.get("apps");
                if (appsObj instanceof List<?> list) {
                    for (Object entry : list) {
                        if (entry instanceof Map<?, ?> m) {
                            String id = stringVal(m.get("appId"));
                            if (!id.isEmpty()) {
                                return id;
                            }
                        }
                    }
                }
                return "";
            } catch (Exception ex) {
                return "";
            }
        }

        public static Optional<Path> resolveLarkBinary(String configuredBinary) {
            String candidateName = (configuredBinary == null || configuredBinary.isBlank())
                    ? System.getenv(ENV_WAKER_LARK_BIN)
                    : configuredBinary.trim();
            if (candidateName == null || candidateName.isBlank()) {
                candidateName = DEFAULT_BINARY_NAME;
            }
            if (candidateName.contains("/") || candidateName.contains("\\")) {
                Path direct = Path.of(candidateName).toAbsolutePath().normalize();
                return Files.isExecutable(direct) ? Optional.of(direct) : Optional.empty();
            }
            for (String dir : List.of("/usr/local/bin", "/usr/bin", "/bin")) {
                Path candidate = Path.of(dir, candidateName);
                if (Files.isExecutable(candidate)) {
                    return Optional.of(candidate);
                }
            }
            String userHome = System.getProperty("user.home");
            if (userHome != null && !userHome.isBlank()) {
                for (Path localCandidate : List.of(
                        Path.of(userHome, ".local", "bin", candidateName),
                        Path.of(userHome, ".npm-global", "bin", candidateName),
                        Path.of(userHome, "go", "bin", candidateName))) {
                    Path normalized = localCandidate.toAbsolutePath().normalize();
                    if (Files.isExecutable(normalized)) {
                        return Optional.of(normalized);
                    }
                }
            }
            String pathEnv = System.getenv("PATH");
            if (pathEnv != null && !pathEnv.isBlank()) {
                for (String entry : pathEnv.split(java.io.File.pathSeparator)) {
                    if (entry == null || entry.isBlank()) {
                        continue;
                    }
                    Path candidate = Path.of(entry.trim(), candidateName);
                    if (Files.isExecutable(candidate)) {
                        return Optional.of(candidate.toAbsolutePath().normalize());
                    }
                }
            }
            return Optional.empty();
        }

        public static boolean isPersonalUserId(String userId) {
            if (userId == null || userId.isBlank()) {
                return false;
            }
            String trimmed = userId.trim();
            if (NON_PERSONAL_USER_IDS.contains(trimmed.toLowerCase())) {
                return false;
            }
            return SAFE_USER_ID_PATTERN.matcher(trimmed).matches() && !".".equals(trimmed) && !"..".equals(trimmed);
        }

        private static String validateUserId(String userId) {
            if (userId == null || userId.isBlank()) {
                throw new WakerException(ErrorCode.INVALID_ARGUMENT, "userId must not be blank for Lark profile");
            }
            String trimmed = userId.trim();
            if (NON_PERSONAL_USER_IDS.contains(trimmed.toLowerCase())) {
                throw new WakerException(
                        ErrorCode.FORBIDDEN,
                        "System or anonymous user cannot access personal Lark profile: " + trimmed);
            }
            if (".".equals(trimmed)
                    || "..".equals(trimmed)
                    || trimmed.contains("..")
                    || !SAFE_USER_ID_PATTERN.matcher(trimmed).matches()) {
                throw new WakerException(
                        ErrorCode.PATH_TRAVERSAL_DENIED, "Invalid userId for Lark profile: " + trimmed);
            }
            return trimmed;
        }

        private static void ensureOwnerOnlyDirectory(Path dir) {
            try {
                if (!Files.exists(dir)) {
                    Files.createDirectories(dir);
                    try {
                        Files.setPosixFilePermissions(
                                dir,
                                EnumSet.of(
                                        PosixFilePermission.OWNER_READ,
                                        PosixFilePermission.OWNER_WRITE,
                                        PosixFilePermission.OWNER_EXECUTE));
                    } catch (UnsupportedOperationException | IOException ignored) {
                        // Best-effort POSIX permission hardening
                    }
                }
            } catch (IOException ex) {
                log.warn("Failed to create Lark profile directory {}: {}", dir, ex.getMessage());
                throw new WakerException(ErrorCode.SANDBOX_EXECUTION_ERROR, "初始化个人飞书隔离目录失败", ex);
            }
        }

        private static boolean hasAnyFile(Path dir) {
            try (Stream<Path> entries = Files.list(dir)) {
                return entries.findAny().isPresent();
            } catch (IOException ex) {
                return false;
            }
        }

        private static String stringVal(Object value) {
            return value == null ? "" : String.valueOf(value).trim();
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
