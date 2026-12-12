package com.waker.sandbox;

import com.waker.common.error.ErrorCode;
import com.waker.common.error.WakerException;
import java.nio.file.Path;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.concurrent.ConcurrentHashMap;
import java.util.function.BiFunction;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * Manages per-workspace sandbox lifecycle: serialized acquisition, lease checkout, idle TTL eviction,
 * and {@link SandboxRunner} execution contract.
 */
public final class SandboxManager implements SandboxRunner, AutoCloseable {

    private static final Logger log = LoggerFactory.getLogger(SandboxManager.class);

    private final SandboxProperties properties;
    private final Path workspaceRoot;
    private final AcquireSerializer acquireSerializer = new AcquireSerializer();
    private final FileOperationLock fileOperationLock = new FileOperationLock();
    private final ConcurrentHashMap<String, Sandbox> sandboxes = new ConcurrentHashMap<>();
    private final BiFunction<String, Path, Sandbox> sandboxFactory;

    public SandboxManager(SandboxProperties properties) {
        this(properties, defaultFactory(properties));
    }

    public SandboxManager(SandboxProperties properties, BiFunction<String, Path, Sandbox> sandboxFactory) {
        this.properties = Objects.requireNonNull(properties, "properties must not be null");
        this.workspaceRoot =
                Path.of(properties.workspaceRoot()).toAbsolutePath().normalize();
        this.sandboxFactory = Objects.requireNonNull(sandboxFactory, "sandboxFactory must not be null");
    }

    private static BiFunction<String, Path, Sandbox> defaultFactory(SandboxProperties properties) {
        if ("docker".equalsIgnoreCase(properties.mode())) {
            return (workspaceId, dir) -> new DockerArm64Sandbox(workspaceId, dir, properties);
        }
        return (workspaceId, dir) -> new LocalProcessSandbox(workspaceId, dir, properties);
    }

    @Override
    public ExecResult execute(String workspaceId, String command, Duration timeout) {
        Integer timeoutSeconds = null;
        if (timeout != null) {
            if (timeout.isZero() || timeout.isNegative()) {
                throw new WakerException(ErrorCode.INVALID_ARGUMENT, "Timeout must be positive");
            }
            timeoutSeconds = (int) Math.max(1L, (timeout.toMillis() + 999L) / 1000L);
        }
        try (SandboxClientLease lease = acquire(workspaceId)) {
            SandboxCommandResult result =
                    lease.sandbox().execute(command, timeoutSeconds, Map.of(), lease.commandScope());
            return result.toExecResult();
        }
    }

    public SandboxClientLease acquire(String workspaceId) {
        return acquire(workspaceId, null);
    }

    public SandboxClientLease acquire(String workspaceId, CommandScope commandScope) {
        String safeWorkspaceId = sanitizeWorkspaceId(workspaceId);
        Sandbox sandbox = acquireSerializer.executeSerialized(safeWorkspaceId, () -> {
            Sandbox existing = sandboxes.get(safeWorkspaceId);
            if (existing != null && existing.isAlive()) {
                existing.touch();
                return existing;
            }
            Path workspaceDir = SafePathValidator.resolveWithinRoot(workspaceRoot, safeWorkspaceId);
            Sandbox created = sandboxFactory.apply(safeWorkspaceId, workspaceDir);
            sandboxes.put(safeWorkspaceId, created);
            return created;
        });
        return new SandboxClientLease(sandbox, commandScope);
    }

    public FileOperationLock fileOperationLock() {
        return fileOperationLock;
    }

    public AcquireSerializer acquireSerializer() {
        return acquireSerializer;
    }

    public SandboxProperties properties() {
        return properties;
    }

    /**
     * Resolves the normalized host directory for the given {@code workspaceId} without starting a sandbox process.
     */
    public Path resolveWorkspaceDir(String workspaceId) {
        String safeWorkspaceId = sanitizeWorkspaceId(workspaceId);
        return SafePathValidator.resolveWithinRoot(workspaceRoot, safeWorkspaceId);
    }

    public int activeCount() {
        return sandboxes.size();
    }

    public int evictIdleSandboxes() {
        return evictIdleSandboxes(Instant.now());
    }

    public int evictIdleSandboxes(Instant now) {
        Objects.requireNonNull(now, "now must not be null");
        Duration ttl = Duration.ofSeconds(properties.idleTtlSeconds());
        List<String> expired = new ArrayList<>();
        for (Map.Entry<String, Sandbox> entry : sandboxes.entrySet()) {
            Instant lastUsed = entry.getValue().lastUsedAt();
            if (Duration.between(lastUsed, now).compareTo(ttl) >= 0) {
                expired.add(entry.getKey());
            }
        }
        int evicted = 0;
        for (String workspaceId : expired) {
            if (destroy(workspaceId)) {
                evicted++;
            }
        }
        return evicted;
    }

    public boolean destroy(String workspaceId) {
        if (workspaceId == null || workspaceId.isBlank()) {
            return false;
        }
        String safeWorkspaceId = sanitizeWorkspaceId(workspaceId);
        return acquireSerializer.executeSerialized(safeWorkspaceId, () -> {
            Sandbox removed = sandboxes.remove(safeWorkspaceId);
            if (removed == null) {
                return false;
            }
            try {
                removed.destroy();
            } catch (Exception ex) {
                log.warn("Error destroying sandbox for workspace {}: {}", safeWorkspaceId, ex.getMessage());
            }
            return true;
        });
    }

    @Override
    public void close() {
        for (String workspaceId : new ArrayList<>(sandboxes.keySet())) {
            destroy(workspaceId);
        }
    }

    private static String sanitizeWorkspaceId(String workspaceId) {
        if (workspaceId == null || workspaceId.isBlank()) {
            throw new WakerException(ErrorCode.INVALID_ARGUMENT, "workspaceId must not be blank");
        }
        String trimmed = workspaceId.trim();
        if (".".equals(trimmed)
                || trimmed.contains("..")
                || trimmed.contains("/")
                || trimmed.contains("\\")
                || trimmed.indexOf('\0') >= 0) {
            throw new WakerException(ErrorCode.PATH_TRAVERSAL_DENIED, "Invalid workspaceId for sandbox workspace");
        }
        return trimmed;
    }
}
