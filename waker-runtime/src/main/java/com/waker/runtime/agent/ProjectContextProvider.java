package com.waker.runtime.agent;

import java.util.Optional;

/**
 * Resolves the optional {@code <project_context>} system prompt block for an authenticated user and project.
 * Implemented in {@code waker-server} (backed by {@code ProjectService}) to avoid circular module dependencies.
 */
@FunctionalInterface
public interface ProjectContextProvider {

    Optional<String> buildProjectContextPrompt(String projectId, String userId);
}
