package com.waker.sandbox;

import com.waker.common.error.ErrorCode;
import com.waker.common.error.WakerException;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.PosixFilePermission;
import java.util.EnumSet;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.regex.Pattern;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * Provides strictly isolated per-user {@code DWS_CONFIG_DIR} directories so multiple employees can safely
 * invoke the DingTalk Workspace CLI ({@code dws}) without ever sharing credentials or touching host {@code ~/.dws}.
 */
public final class DwsUserProfileEnvProvider implements SandboxEnvProvider {

    public static final String ENV_HOME = "HOME";
    public static final String ENV_DWS_CONFIG_DIR = "DWS_CONFIG_DIR";
    public static final String ENV_DWS_LANG = "DWS_LANG";

    private static final Logger log = LoggerFactory.getLogger(DwsUserProfileEnvProvider.class);
    private static final Pattern SAFE_USER_ID_PATTERN = Pattern.compile("^[A-Za-z0-9._-]{1,96}$");
    private static final Set<String> NON_PERSONAL_USER_IDS = Set.of("system", "anonymous", "guest");

    private final Path profilesRoot;
    private final String defaultLang;

    public DwsUserProfileEnvProvider(Path profilesRoot) {
        this(profilesRoot, "zh");
    }

    public DwsUserProfileEnvProvider(Path profilesRoot, String defaultLang) {
        this.profilesRoot = Objects.requireNonNull(profilesRoot, "profilesRoot must not be null")
                .toAbsolutePath()
                .normalize();
        this.defaultLang = (defaultLang == null || defaultLang.isBlank()) ? "zh" : defaultLang.trim();
    }

    public Path profilesRoot() {
        return profilesRoot;
    }

    /**
     * Resolves (and ensures existence of) the isolated {@code DWS_CONFIG_DIR} for the given human userId.
     * Rejects path traversal attempts and system/anonymous accounts.
     */
    public Path resolveUserConfigDir(String userId) {
        String safeUserId = validateUserId(userId);
        Path userDir = profilesRoot.resolve(safeUserId).normalize();
        if (!userDir.startsWith(profilesRoot) || userDir.equals(profilesRoot)) {
            throw new WakerException(ErrorCode.PATH_TRAVERSAL_DENIED, "Invalid userId for DWS profile directory");
        }
        ensureOwnerOnlyDirectory(profilesRoot);
        ensureOwnerOnlyDirectory(userDir);
        return userDir;
    }

    /**
     * Resolves the user config dir path without creating it on disk.
     */
    public Path peekUserConfigDir(String userId) {
        String safeUserId = validateUserId(userId);
        Path userDir = profilesRoot.resolve(safeUserId).normalize();
        if (!userDir.startsWith(profilesRoot) || userDir.equals(profilesRoot)) {
            throw new WakerException(ErrorCode.PATH_TRAVERSAL_DENIED, "Invalid userId for DWS profile directory");
        }
        return userDir;
    }

    @Override
    public Map<String, String> resolveEnv(String workspaceId, String userId) {
        if (!isPersonalUserId(userId)) {
            return Map.of();
        }
        Path userConfigDir = resolveUserConfigDir(userId);
        Map<String, String> env = new LinkedHashMap<>();
        env.put(ENV_HOME, userConfigDir.toString());
        env.put(ENV_DWS_CONFIG_DIR, userConfigDir.toString());
        env.put(ENV_DWS_LANG, defaultLang);
        return Map.copyOf(env);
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
            throw new WakerException(ErrorCode.INVALID_ARGUMENT, "userId must not be blank for DWS profile");
        }
        String trimmed = userId.trim();
        if (NON_PERSONAL_USER_IDS.contains(trimmed.toLowerCase())) {
            throw new WakerException(
                    ErrorCode.FORBIDDEN, "System or anonymous user cannot access personal DWS profile: " + trimmed);
        }
        if (".".equals(trimmed)
                || "..".equals(trimmed)
                || trimmed.contains("..")
                || !SAFE_USER_ID_PATTERN.matcher(trimmed).matches()) {
            throw new WakerException(ErrorCode.PATH_TRAVERSAL_DENIED, "Invalid userId for DWS profile: " + trimmed);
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
                    // Best-effort POSIX permission hardening (e.g. non-POSIX filesystem)
                }
            }
        } catch (IOException ex) {
            log.warn("Failed to create DWS profile directory {}: {}", dir, ex.getMessage());
            throw new WakerException(
                    ErrorCode.SANDBOX_EXECUTION_ERROR, "Failed to initialize isolated DWS config directory", ex);
        }
    }
}
