package com.waker.server.project;

import com.waker.runtime.agent.ProjectContextProvider;
import java.util.Objects;
import java.util.Optional;
import org.springframework.stereotype.Component;

/**
 * Exposes {@link ProjectService#buildProjectContextPrompt(String, String)} to {@code waker-runtime}
 * agent hooks via {@link ProjectContextProvider}.
 */
@Component
public final class ProjectContextProviderAdapter implements ProjectContextProvider {

    private final ProjectService projectService;

    public ProjectContextProviderAdapter(ProjectService projectService) {
        this.projectService = Objects.requireNonNull(projectService, "projectService must not be null");
    }

    @Override
    public Optional<String> buildProjectContextPrompt(String projectId, String userId) {
        return projectService.buildProjectContextPrompt(projectId, userId);
    }
}
