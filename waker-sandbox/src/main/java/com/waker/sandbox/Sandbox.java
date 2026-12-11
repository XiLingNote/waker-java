package com.waker.sandbox;

import java.nio.file.Path;
import java.time.Instant;
import java.util.Map;

/**
 * Workspace-isolated execution environment supporting shell commands and safe workspace path resolution.
 */
public interface Sandbox {

    String workspaceId();

    default String threadId() {
        return workspaceId();
    }

    Path workspaceDir();

    SandboxCommandResult execute(
            String command, Integer timeoutSeconds, Map<String, String> env, CommandScope commandScope);

    default SandboxCommandResult execute(String command) {
        return execute(command, null, Map.of(), null);
    }

    Path resolvePath(String relativePath);

    Instant lastUsedAt();

    void touch();

    boolean isAlive();

    void destroy();
}
