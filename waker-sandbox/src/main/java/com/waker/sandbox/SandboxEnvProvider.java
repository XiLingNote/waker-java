package com.waker.sandbox;

import java.util.Map;

/**
 * Resolves controlled, non-secret execution environment variables (such as user-isolated CLI config directories)
 * for a sandbox command invocation.
 */
@FunctionalInterface
public interface SandboxEnvProvider {

    SandboxEnvProvider NOOP = (workspaceId, userId) -> Map.of();

    Map<String, String> resolveEnv(String workspaceId, String userId);
}
